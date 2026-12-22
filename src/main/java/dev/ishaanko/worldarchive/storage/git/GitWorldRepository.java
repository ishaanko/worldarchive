package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.core.WorldInventory;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationId;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.support.Observers;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * All Git work for one world's repository; every method blocks. Work that writes, or reads objects
 * that compaction could remove, holds the repository lock; listing refs does not.
 */
final class GitWorldRepository {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");

    private static final Pattern SNAPSHOT_REF =
            Pattern.compile("refs/heads/worldarchive/([0-9a-f-]{36})/([0-9a-f-]{36})");

    // Git's own gc.auto and gc.autoPackLimit defaults.
    private static final int LOOSE_OBJECT_LIMIT = 6_700;

    private static final int PACK_LIMIT = 50;

    private final WorldId worldId;
    private final GitRepository repository;
    private final GitLfsObjects lfs;
    private final GitSnapshotReader reader;
    private final GitSnapshotWriter writer;
    private final Optional<GitRemote> remote;

    GitWorldRepository(WorldId worldId, GitBackendSettings settings, GitCommandRunner runner) {
        this.worldId = worldId;
        this.repository = new GitRepository(settings, runner);
        this.lfs = new GitLfsObjects(repository);
        this.reader = new GitSnapshotReader(repository, lfs);
        this.writer = new GitSnapshotWriter(repository, lfs);
        this.remote = settings.remoteUrl().map(_ -> new GitRemote(repository, worldId));
    }

    GitRepository repository() {
        return repository;
    }

    GitSnapshotReader reader() {
        return reader;
    }

    GitSnapshotWriter writer() {
        return writer;
    }

    GitLfsObjects lfs() {
        return lfs;
    }

    WorldId worldId() {
        return worldId;
    }

    <T> T locked(GitInterruptibleOperation<T> work) throws IOException, InterruptedException, GitStorageException {
        repository.requireFolder();
        return GitRepositoryLock.withLock(repository.directory(), repository.settings().commandTimeout(), work);
    }

    /** A snapshot that is not uploaded, by the setting or by a failure, stays here. */
    DestinationResult createBackup(BackupCapture capture, ProgressListener listener) {
        BackupManifest manifest = capture.manifest();
        OperationId operationId = OperationId.create();
        Progress progress = (phase, message) -> Observers.safely(() -> listener.onProgress(new OperationProgress(
                operationId, manifest.worldId(), Optional.of(manifest.backupId()), BackupOperation.CREATE, phase, 0, 0,
                message)));
        try {
            requireStorablePaths(capture.inventory());
            return locked(() -> {
                LocalDate day = LocalDate.ofInstant(manifest.createdAt(), repository.settings().clock().getZone());
                boolean uploads = remote.isPresent() && remote.get().uploadsOn(day);
                progress.report(OperationPhase.WRITING, "Writing the Git snapshot");
                repository.prepare();
                List<GitSnapshot> earlier = snapshots();
                Instant committedAt = manifest.createdAt().truncatedTo(ChronoUnit.SECONDS);
                // Decided before the publish, so after it only the upload can stop, and a cancel leaves it pending.
                boolean moveMain = earlier.stream().noneMatch(other -> other.committedAt().isAfter(committedAt));
                GitSnapshot snapshot = writeAndPublish(capture, earlier, progress);
                packIfNeeded();
                if (!uploads) {
                    progress.report(OperationPhase.COMPLETE, "Git snapshot complete");
                    DestinationResult local = DestinationResult.success(DestinationType.GIT, snapshot.refName());
                    return remote.isPresent() ? local.withSync(SyncStatus.NOT_SYNCED) : local;
                }
                progress.report(OperationPhase.PUBLISHING, "Uploading the Git snapshot");
                return remote.orElseThrow().upload(snapshot, moveMain, day);
            });
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return DestinationResult.failed(DestinationType.GIT, "The Git backup was cancelled");
        } catch (IOException | GitStorageException exception) {
            if (exception instanceof ClosedByInterruptException || Thread.currentThread().isInterrupted()) {
                return DestinationResult.failed(DestinationType.GIT, "The Git backup was cancelled");
            }
            progress.report(OperationPhase.FAILED, "Git snapshot failed");
            return DestinationResult.failed(DestinationType.GIT, SafeText.from(exception, "Git storage failed", 1_024));
        }
    }

    private interface Progress {
        void report(OperationPhase phase, String message);
    }

    private GitSnapshot writeAndPublish(BackupCapture capture, List<GitSnapshot> earlier, Progress progress)
            throws IOException, InterruptedException, GitStorageException {
        BackupManifest manifest = capture.manifest();
        Optional<GitSnapshot> newest = earlier.stream().max(Comparator.comparing(GitSnapshot::committedAt));
        GitSnapshotWriter.Written written = writer.write(capture, repository.settings().lfsPatterns(),
                newest.isPresent() ? reader.reusableRegions(newest.get()) : Map.of());
        GitSnapshot snapshot = new GitSnapshot(worldId, manifest.backupId(),
                GitSnapshot.refName(worldId, manifest.backupId()), written.commitId(),
                manifest.createdAt().truncatedTo(ChronoUnit.SECONDS));
        progress.report(OperationPhase.VERIFYING, "Verifying the Git snapshot");
        reader.verifyWritten(snapshot, capture.inventory());
        repository.updateRefs(snapshot.refName(), snapshot.commitId(),
                "create " + snapshot.refName() + " " + snapshot.commitId(),
                "delete " + written.privateRef() + " " + snapshot.commitId());
        return snapshot;
    }

    /** Newest first. */
    List<GitSnapshot> snapshots() throws IOException, InterruptedException, GitStorageException {
        if (!Files.isDirectory(repository.directory(), LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        String listing = repository.git("for-each-ref", "--sort=-committerdate",
                "--format=%(refname)%09%(objectname)%09%(committerdate:unix)", "refs/heads/worldarchive/" + worldId + "/");
        List<GitSnapshot> snapshots = new ArrayList<>();
        for (String line : listing.lines().filter(line -> !line.isBlank()).toList()) {
            String[] fields = line.split("\t", -1);
            Matcher ref = SNAPSHOT_REF.matcher(fields[0]);
            if (fields.length != 3 || !ref.matches()) {
                continue;
            }
            try {
                snapshots.add(new GitSnapshot(WorldId.parse(ref.group(1)), BackupId.parse(ref.group(2)),
                        fields[0], fields[1], Instant.ofEpochSecond(Long.parseLong(fields[2]))));
            } catch (IllegalArgumentException exception) {
                throw new GitStorageException("Git returned an invalid WorldArchive snapshot ref", exception);
            }
        }
        return List.copyOf(snapshots);
    }

    private static Optional<GitSnapshot> find(List<GitSnapshot> snapshots, BackupId backupId) {
        return snapshots.stream().filter(snapshot -> snapshot.backupId().equals(backupId)).findFirst();
    }

    private Optional<GitSnapshot> snapshot(BackupId backupId)
            throws IOException, InterruptedException, GitStorageException {
        return find(snapshots(), backupId);
    }

    /** A damaged copy is a failed verification, not an error. */
    GitVerification verifyLocal(BackupId backupId) throws IOException, InterruptedException, GitStorageException {
        return locked(() -> {
            GitSnapshot snapshot = snapshot(backupId).orElseThrow(GitWorldRepository::noLocalCopy);
            try {
                return GitVerification.verified(
                        reader.verify(snapshot, GitSnapshotReader.LfsCheck.CONTENT).manifest().manifest());
            } catch (IOException | GitStorageException exception) {
                return GitVerification.failed(SafeText.from(exception, "Git verification failed", 1_024));
            }
        });
    }

    /** A missing or damaged local copy is replaced by the remote's, which is then the one checked. */
    GitVerification verifyRestorable(BackupId backupId, BackupManifest expected)
            throws IOException, InterruptedException, GitStorageException {
        return locked(() -> {
            Optional<GitSnapshot> local = snapshot(backupId);
            Optional<Exception> localProblem = Optional.empty();
            if (local.isPresent()) {
                try {
                    requireExpected(reader.verify(local.get(), GitSnapshotReader.LfsCheck.CONTENT), expected);
                    return GitVerification.verified(expected);
                } catch (IOException | GitStorageException exception) {
                    if (remote.isEmpty()) {
                        throw exception;
                    }
                    localProblem = Optional.of(exception);
                }
            }
            fromRemote(backupId, expected, local, Optional.empty(), localProblem);
            return GitVerification.verified(expected);
        });
    }

    /** When this computer's copy is missing or damaged, the staging folder is emptied and the remote's is used. */
    void restore(BackupId backupId, BackupManifest expected, Path staging)
            throws IOException, InterruptedException, GitStorageException {
        requireEmptyFolder(staging);
        requireFreeSpace(staging, expected.sourceByteCount());
        locked(() -> {
            Optional<GitSnapshot> local = snapshot(backupId);
            Optional<Exception> localProblem = Optional.empty();
            if (local.isPresent()) {
                try {
                    reader.restore(local.get(), expected, staging);
                    return null;
                } catch (IOException | GitStorageException exception) {
                    if (remote.isEmpty() || Thread.currentThread().isInterrupted()) {
                        throw exception;
                    }
                    localProblem = Optional.of(exception);
                    GitTemporaryFiles.deleteContents(staging);
                }
            }
            fromRemote(backupId, expected, local, Optional.of(staging), localProblem);
            return null;
        });
    }

    /**
     * Downloads the backup into a private ref, checks it (writing its files when restoring) and keeps
     * it as this computer's copy.
     */
    private void fromRemote(BackupId backupId, BackupManifest expected, Optional<GitSnapshot> local,
            Optional<Path> staging, Optional<Exception> localProblem)
            throws IOException, InterruptedException, GitStorageException {
        if (remote.isEmpty()) {
            throw noLocalCopy();
        }
        try {
            repository.prepare();
            GitRemote.Branch branch = remote.get().branches().of(backupId).stream().findFirst()
                    .orElseThrow(() -> new GitStorageException("The Git remote does not have this backup"));
            String privateRef = GitRemote.temporaryRef();
            try {
                String commit = remote.get().fetch(branch, privateRef);
                lfs.downloading(() -> {
                    remote.get().fetchLfsObjects(commit);
                    return null;
                });
                String refName = GitSnapshot.refName(worldId, backupId);
                GitSnapshot fetched = new GitSnapshot(worldId, backupId, refName, commit,
                        expected.createdAt().truncatedTo(ChronoUnit.SECONDS));
                if (staging.isPresent()) {
                    reader.restore(fetched, expected, staging.get());
                } else {
                    requireExpected(reader.verify(fetched, GitSnapshotReader.LfsCheck.CONTENT), expected);
                }
                repository.updateRefs(List.of(
                        local.map(old -> "update " + refName + " " + commit + " " + old.commitId())
                                .orElse("create " + refName + " " + commit),
                        "delete " + privateRef + " " + commit));
            } finally {
                repository.deleteRef(privateRef);
            }
        } catch (IOException | GitStorageException exception) {
            localProblem.ifPresent(exception::addSuppressed);
            throw exception;
        }
    }

    Map<BackupId, GitDeletion> delete(Set<BackupId> backupIds)
            throws IOException, InterruptedException, GitStorageException {
        // A repository removed from the default folder still has remote copies to delete. One missing from
        // a chosen folder may be on a drive that is away: it may hold the backups, so nothing is deleted.
        if (!Files.isDirectory(repository.directory(), LinkOption.NOFOLLOW_LINKS)
                && !repository.removedFromDefaultFolder()) {
            throw new GitStorageException("This world's Git backups are in " + repository.directory() + ", which"
                    + " cannot be reached, so nothing was deleted. Check that its drive is connected and try again.");
        }
        return locked(() -> {
            Map<BackupId, GitSnapshot> local = snapshots().stream().collect(Collectors.toMap(
                    GitSnapshot::backupId, snapshot -> snapshot, (first, _) -> first, LinkedHashMap::new));
            if (remote.isPresent() || !local.isEmpty()) {
                repository.prepare();
            }
            Map<BackupId, GitDeletion> results;
            try {
                results = new GitSnapshotDeleter(repository, remote).delete(local, backupIds);
            } catch (IOException | GitStorageException exception) {
                GitDeletion failed = GitDeletion.failed(SafeText.from(exception, "The Git delete failed", 1_024));
                results = backupIds.stream().collect(Collectors.toMap(id -> id, _ -> failed));
            }
            boolean removedHere = results.entrySet().stream().anyMatch(result ->
                    result.getValue().outcome() == GitDeletion.Outcome.DELETED && local.containsKey(result.getKey()));
            if (removedHere && !Thread.currentThread().isInterrupted()) {
                compactQuietly();
            }
            return results;
        });
    }

    /** The remote is never contacted. */
    boolean deleteLocal(BackupId backupId) throws IOException, InterruptedException, GitStorageException {
        return locked(() -> {
            Optional<GitSnapshot> snapshot = snapshot(backupId);
            if (snapshot.isEmpty()) {
                return false;
            }
            GitDeletion deletion = new GitSnapshotDeleter(repository, Optional.empty())
                    .delete(Map.of(backupId, snapshot.get()), Set.of(backupId))
                    .get(backupId);
            if (deletion.failed()) {
                throw new GitStorageException(deletion.message());
            }
            return true;
        });
    }

    Map<BackupId, String> remoteCommits() throws IOException, InterruptedException, GitStorageException {
        return remote.isEmpty() ? Map.of() : locked(() -> remote.get().branches().commits());
    }

    DestinationResult sync(BackupId backupId) throws IOException, InterruptedException, GitStorageException {
        return locked(() -> {
            List<GitSnapshot> local = snapshots();
            GitSnapshot snapshot = find(local, backupId).orElseThrow(GitWorldRepository::noLocalCopy);
            reader.verify(snapshot, GitSnapshotReader.LfsCheck.SIZE);
            if (remote.isEmpty()) {
                return DestinationResult.success(DestinationType.GIT, snapshot.refName());
            }
            // A repository that an older version wrote gets the current settings before it uploads.
            repository.prepare();
            return remote.get().sync(snapshot, local, LocalDate.now(repository.settings().clock()));
        });
    }

    /**
     * Frees the space of deleted snapshots: drops the refs that could keep them alive (the old local
     * history branch and private refs a stopped operation left), lets Git remove every unreachable
     * object, then deletes each LFS object no remaining object points at.
     */
    void compact() throws IOException, InterruptedException, GitStorageException {
        locked(() -> {
            if (!repository.exists()) {
                return null;
            }
            repository.prepare();
            String keeping = repository.git("for-each-ref", "--format=delete %(refname) %(objectname)",
                    "refs/heads/main", "refs/worldarchive/");
            repository.updateRefs(keeping.lines().filter(line -> !line.isBlank()).toList());
            repository.git("gc", "--prune=now", "--quiet");
            deleteUnreferencedLfsObjects(reader.referencedLfsObjects());
            return null;
        });
    }

    /** For after a delete or a conversion, which a compaction problem never fails. */
    void compactQuietly() {
        try {
            compact();
        } catch (IOException | GitStorageException exception) {
            LOGGER.warn("Git could not free the space of old backups of world {}: {}",
                    worldId, SafeText.from(exception, "", 512));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    GitConversion convert(ProgressListener listener) throws IOException, InterruptedException, GitStorageException {
        if (!repository.exists()) {
            return new GitConversion(List.of(), 0, List.of(), 0, false);
        }
        return locked(() -> {
            repository.prepare();
            return new GitSnapshotConverter(this).convert(listener);
        });
    }

    int oldFormatCount() throws IOException, InterruptedException, GitStorageException {
        return repository.exists() ? locked(() -> new GitSnapshotConverter(this).oldFormatCount()) : 0;
    }

    /** Downloads the LFS objects of an imported snapshot from its source and checks it fully. */
    GitVerification hydrate(BackupId backupId, BackupManifest expected, String expectedCommit, String sourceUrl)
            throws IOException, InterruptedException, GitStorageException {
        return locked(() -> {
            repository.prepare();
            GitSnapshot snapshot = snapshot(backupId).orElseThrow(GitWorldRepository::noLocalCopy);
            if (!snapshot.commitId().equals(expectedCommit)) {
                throw new GitStorageException("The imported Git snapshot no longer matches its source");
            }
            lfs.downloading(() -> repository.network("-c", "remote.worldarchive-import.url=" + sourceUrl,
                    "lfs", "fetch", "worldarchive-import", snapshot.commitId()));
            requireExpected(reader.verify(snapshot, GitSnapshotReader.LfsCheck.CONTENT), expected);
            return GitVerification.verified(expected);
        });
    }

    private static void requireExpected(GitSnapshotReader.Contents contents, BackupManifest expected)
            throws GitStorageException {
        if (!contents.manifest().manifest().equals(expected)) {
            throw new GitStorageException("The Git snapshot does not match the backup in the catalog");
        }
    }

    private static void requireStorablePaths(WorldInventory inventory) throws GitStorageException {
        for (WorldInventory.Entry file : inventory.files()) {
            try {
                PortablePath.requireGitSafe(file.path(), GitTreeValidator.INTERNAL_ROOT_NAMES);
            } catch (IllegalArgumentException exception) {
                List<String> segments = List.of(file.path().split("/"));
                int git = 0;
                while (git < segments.size() && !segments.get(git).equalsIgnoreCase(".git")) {
                    git++;
                }
                if (git < segments.size()) {
                    String folder = git == 0 ? "the world folder" : String.join("/", segments.subList(0, git));
                    throw new GitStorageException("Git backups cannot store the nested Git repository in "
                            + folder + ". Remove its .git folder or use ZIP backups.");
                }
                throw new GitStorageException("Git backups cannot store " + file.path()
                        + " because WorldArchive uses that name itself. Rename it or use ZIP backups.");
            }
        }
    }

    private static void requireEmptyFolder(Path staging) throws IOException, GitStorageException {
        GitRepository.requireOrdinaryFolder(staging, "A Git restore needs an empty folder that is not a link");
        try (Stream<Path> children = Files.list(staging)) {
            if (children.findAny().isPresent()) {
                throw new GitStorageException("A Git restore needs an empty folder");
            }
        }
    }

    private static void requireFreeSpace(Path staging, long needed) throws IOException, GitStorageException {
        long usable = Files.getFileStore(staging).getUsableSpace();
        if (usable < needed) {
            throw new GitStorageException("There is not enough free space to restore this backup: it needs "
                    + megabytes(needed) + " and " + megabytes(usable) + " is free. Free some space and try again.");
        }
    }

    private static String megabytes(long bytes) {
        return Math.max(1, (bytes + 999_999) / 1_000_000) + " MB";
    }

    /** Lets Git pack loose objects when there are many, or merge packs when there are many. */
    private void packIfNeeded() {
        Path objects = repository.directory().resolve("objects");
        try (Stream<Path> loose = listOrEmpty(objects.resolve("17"));
                Stream<Path> packs = listOrEmpty(objects.resolve("pack"))) {
            long looseEstimate = loose.count() * 256;
            long packCount = packs.filter(pack -> pack.getFileName().toString().endsWith(".pack")).count();
            if (looseEstimate > LOOSE_OBJECT_LIMIT || packCount > PACK_LIMIT) {
                repository.git("-c", "gc.auto=" + LOOSE_OBJECT_LIMIT, "-c", "gc.autoDetach=false",
                        "gc", "--auto", "--quiet");
            }
        } catch (IOException | GitStorageException exception) {
            LOGGER.warn("Git could not pack the objects of world {}: {}", worldId, SafeText.from(exception, "", 512));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static Stream<Path> listOrEmpty(Path folder) throws IOException {
        return Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) ? Files.list(folder) : Stream.empty();
    }

    private void deleteUnreferencedLfsObjects(Set<String> referenced) throws IOException {
        Path root = lfs.root();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        long missing = referenced.stream().filter(sha256 -> !Files.isRegularFile(lfs.path(sha256))).count();
        if (missing > 0) {
            LOGGER.warn("{} Git LFS objects that backups of world {} use are missing; Verify reports which backups",
                    missing, worldId);
        }
        try (Stream<Path> files = Files.find(root, 3, (_, attributes) -> attributes.isRegularFile())) {
            for (Path object : files.toList()) {
                String name = object.getFileName().toString();
                if (GitRepository.isSha256(name) && !referenced.contains(name)) {
                    Files.deleteIfExists(object);
                }
            }
        }
    }

    private static GitStorageException noLocalCopy() {
        return new GitStorageException("This computer has no Git copy of the backup");
    }
}
