package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.OperationId;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.support.FileSystemSafety;
import dev.ishaanko.worldarchive.support.Observers;
import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.lang.foreign.Arena;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// A ref moves only to a fully checked commit, in one compare-and-swap; only compaction deletes old objects.
final class GitSnapshotConverter {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private final GitWorldRepository world;
    private final GitRepository repository;
    private final GitSnapshotReader reader;
    private final List<GitSnapshot> converted = new ArrayList<>();

    GitSnapshotConverter(GitWorldRepository world) {
        this.world = world;
        this.repository = world.repository();
        this.reader = world.reader();
    }

    GitConversion convert(ProgressListener listener) throws IOException, InterruptedException, GitStorageException {
        long before = FileSystemSafety.treeBytes(repository.directory());
        List<GitSnapshot> snapshots = world.snapshots().stream()
                .sorted(Comparator.comparing(GitSnapshot::committedAt).thenComparing(snapshot -> snapshot.refName()))
                .toList();
        OperationId operationId = OperationId.create();
        List<GitConversion.Failure> failures = new ArrayList<>();
        int unchanged = 0;
        boolean cancelled = false;
        Map<String, GitRegionFile> previous = Map.of();
        for (int index = 0; index < snapshots.size() && !cancelled; index++) {
            GitSnapshot snapshot = snapshots.get(index);
            if (Thread.currentThread().isInterrupted()) {
                cancelled = true;
                break;
            }
            report(listener, operationId, snapshot, index, snapshots.size());
            try {
                Optional<Map<String, GitLfsPointer>> wholeRegions = wholeFileRegions(snapshot);
                Optional<List<GitRegionFile>> regions = wholeRegions.isEmpty()
                        ? Optional.empty()
                        : convert(snapshot, wholeRegions.get(), previous);
                if (regions.isPresent()) {
                    previous = byPath(regions.get());
                } else {
                    unchanged++;
                    if (wholeRegions.isEmpty()) {
                        previous = reader.reusableRegions(snapshot);
                    }
                }
            } catch (InterruptedException | ClosedByInterruptException stopped) {
                cancelled = true;
            } catch (IOException | GitStorageException failure) {
                if (Thread.currentThread().isInterrupted()) {
                    cancelled = true;
                } else {
                    String reason = SafeText.from(failure, "It could not be read", 512);
                    LOGGER.warn("Git could not convert backup {}: {}", snapshot.backupId(), reason);
                    failures.add(new GitConversion.Failure(snapshot.backupId(), snapshot.committedAt(), reason));
                }
            }
        }
        if (cancelled) {
            Thread.currentThread().interrupt();
        } else {
            world.compactQuietly();
        }
        return new GitConversion(converted.stream().map(GitSnapshot::backupId).toList(), unchanged, failures,
                bytesFreedSince(before), cancelled);
    }

    int oldFormatCount() throws IOException, InterruptedException, GitStorageException {
        int count = 0;
        List<GitSnapshot> snapshots = world.snapshots();
        Set<String> bucketed = bucketedCommits(snapshots);
        for (GitSnapshot snapshot : snapshots) {
            if (bucketed.contains(snapshot.commitId())) {
                continue;
            }
            Optional<Map<String, GitLfsPointer>> regions = wholeFileRegions(snapshot);
            if (regions.isPresent() && anyBucketable(regions.get().values())) {
                count++;
            }
        }
        return count;
    }

    // Git also answers "missing" for a snapshot it cannot follow, so one that is not named here must still be read.
    private Set<String> bucketedCommits(List<GitSnapshot> snapshots)
            throws IOException, InterruptedException, GitStorageException {
        String folder = GitRegionFile.TREE_FOLDER.substring(0, GitRegionFile.TREE_FOLDER.length() - 1);
        String request = snapshots.stream()
                .map(snapshot -> snapshot.commitId() + ":" + folder + "\n")
                .collect(Collectors.joining());
        Set<String> bucketed = new HashSet<>();
        repository.stream(GitCommand.Input.utf8(request), output -> {
            GitObjectStream answers = new GitObjectStream(output);
            for (GitSnapshot snapshot : snapshots) {
                if (answers.next(snapshot.commitId()).type().equals("tree")) {
                    bucketed.add(snapshot.commitId());
                }
            }
        }, "cat-file", "--batch-check");
        return bucketed;
    }

    private Optional<List<GitRegionFile>> convert(GitSnapshot snapshot, Map<String, GitLfsPointer> wholeRegions,
            Map<String, GitRegionFile> previous) throws IOException, InterruptedException, GitStorageException {
        if (wholeRegions.isEmpty()) {
            return Optional.empty();
        }
        GitSnapshotReader.Contents old = reader.verify(snapshot, GitSnapshotReader.LfsCheck.CONTENT);
        Optional<GitSnapshotWriter.Written> written = world.writer().convert(snapshot.commitId(),
                old.manifest(), regionsOf(old), previous);
        if (written.isEmpty()) {
            return Optional.empty();
        }
        String privateRef = written.get().privateRef();
        try {
            GitSnapshot fresh = new GitSnapshot(snapshot.worldId(), snapshot.backupId(), snapshot.refName(),
                    written.get().commitId(), snapshot.committedAt());
            GitSnapshotReader.Contents contents = reader.verify(fresh, GitSnapshotReader.LfsCheck.CONTENT);
            if (!contents.inventory().equals(old.inventory())
                    || !contents.manifest().manifest().equals(old.manifest().manifest())
                    || !contents.manifest().lfsPatterns().equals(old.manifest().lfsPatterns())) {
                throw new GitStorageException("The converted backup does not hold the same files as the old one,"
                        + " so the old one was kept");
            }
            move(snapshot, fresh.commitId(), privateRef);
            return Optional.of(contents.regions());
        } catch (IOException | InterruptedException | GitStorageException failure) {
            try {
                repository.deleteRef(privateRef);
            } catch (IOException | GitStorageException leftForCompaction) {
                failure.addSuppressed(leftForCompaction);
            }
            throw failure;
        }
    }

    // Counted at once: whatever stops the work after the move, the remote still holds the old form.
    private void move(GitSnapshot snapshot, String commit, String privateRef)
            throws IOException, InterruptedException, GitStorageException {
        try {
            repository.updateRefs(snapshot.refName(), commit,
                    "update " + snapshot.refName() + " " + commit + " " + snapshot.commitId(),
                    "delete " + privateRef + " " + commit);
        } catch (IOException | InterruptedException | GitStorageException failure) {
            // Closing the game interrupts twice, and the second one can stop the look at the ref inside updateRefs.
            if (!GitRepository.uninterruptibly(() -> repository.resolve(snapshot.refName()))
                    .equals(Optional.of(commit))) {
                throw failure;
            }
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        converted.add(snapshot);
    }

    private Optional<Map<String, GitLfsPointer>> wholeFileRegions(GitSnapshot snapshot)
            throws IOException, InterruptedException, GitStorageException {
        List<GitTreeValidator.Listing> listing = new ArrayList<>(1);
        repository.stream(GitCommand.Input.NONE, output -> listing.add(GitTreeValidator.read(output)),
                "ls-tree", "-r", "-z", "--full-tree", snapshot.commitId());
        if (!listing.getFirst().regions().isEmpty()) {
            return Optional.empty();
        }
        List<GitTreeEntry> candidates = listing.getFirst().files().stream()
                .filter(entry -> Region.isRegionFile(entry.path()))
                .toList();
        Map<String, GitLfsPointer> regions = new HashMap<>();
        if (candidates.isEmpty()) {
            return Optional.of(regions);
        }
        String request = candidates.stream().map(entry -> entry.objectId() + "\n").collect(Collectors.joining());
        repository.stream(GitCommand.Input.utf8(request), output -> {
            GitObjectStream objects = new GitObjectStream(output);
            for (GitTreeEntry entry : candidates) {
                GitObjectStream.Header header = objects.next(entry.path());
                if (header.missing()) {
                    throw new GitStorageException("The Git snapshot is missing the file " + entry.path());
                }
                if (header.size() >= GitLfsPointer.MAXIMUM_BYTES) {
                    objects.skip(header);
                    continue;
                }
                GitLfsPointer.parse(objects.bytes(header, GitLfsPointer.MAXIMUM_BYTES))
                        .ifPresent(pointer -> regions.put(entry.path(), pointer));
            }
        }, "cat-file", "--batch");
        return Optional.of(regions);
    }

    private static Map<String, GitLfsPointer> regionsOf(GitSnapshotReader.Contents contents) {
        return contents.lfsFiles().entrySet().stream()
                .filter(file -> Region.isRegionFile(file.getKey()))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private boolean anyBucketable(Iterable<GitLfsPointer> regions) throws IOException {
        for (GitLfsPointer region : regions) {
            if (!world.lfs().hasSize(region)) {
                return true;
            }
            if (region.size() > Region.MAXIMUM_FILE_BYTES) {
                continue;
            }
            try (Arena arena = Arena.ofConfined()) {
                if (GitLfsObjects.read(world.lfs().path(region.sha256()), region.size(), arena)
                        .flatMap(Region::parse).isPresent()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<String, GitRegionFile> byPath(List<GitRegionFile> regions) {
        return regions.stream().collect(Collectors.toMap(GitRegionFile::path, region -> region));
    }

    private void report(ProgressListener listener, OperationId operationId, GitSnapshot snapshot, int index, int total) {
        Observers.safely(() -> listener.onProgress(new OperationProgress(operationId, snapshot.worldId(),
                Optional.of(snapshot.backupId()), BackupOperation.CONVERT, OperationPhase.WRITING, index, total,
                "Converting backup " + (index + 1) + " of " + total)));
    }

    // The snapshots have moved by now, so failing here would hide from the backup list which ones.
    private OptionalLong bytesFreedSince(long before) {
        try {
            long freed = before - FileSystemSafety.treeBytes(repository.directory());
            return freed > 0 ? OptionalLong.of(freed) : OptionalLong.empty();
        } catch (IOException failure) {
            LOGGER.warn("The space that converting backups of world {} freed could not be measured: {}",
                    world.worldId(), SafeText.from(failure, "the Git folder cannot be read", 512));
            return OptionalLong.empty();
        }
    }
}
