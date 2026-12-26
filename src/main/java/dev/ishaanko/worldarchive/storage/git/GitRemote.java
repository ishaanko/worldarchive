package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.support.AtomicFiles;
import dev.ishaanko.worldarchive.support.ParallelWork;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GitRemote {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final String COPY_IS_SAFE = "This computer's Git copy is safe.";
    // Persisted: remote backups depend on these names. main follows the newest backup.
    private static final String MAIN = "refs/heads/main";
    private static final String BRANCHES = "refs/heads/backups/";
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("uuuu-MM-dd/HH-mm-ss'Z'").withZone(ZoneOffset.UTC);
    private static final Pattern BRANCH =
            Pattern.compile(BRANCHES + "(\\d{4}-\\d{2}-\\d{2}/\\d{2}-\\d{2}-\\d{2}Z)-([0-9a-f-]{36})");
    private static final String SOURCE_IDENTITY = "source-identity: ";
    private static final String COMMITTER = "committer WorldArchive <worldarchive@localhost> ";
    private static final String PLACEHOLDER = "WorldArchive: all backups were deleted";
    private static final String LAST_UPLOAD = "worldarchive/last-upload";
    private static final int LAST_UPLOAD_BYTES = 4_096;
    /** Git LFS names this many objects per request, GitHub refuses more, and it waits for each answer. */
    private static final int LFS_BATCH = 100;
    private static final int LFS_PUSHES = 4;
    /** The Git LFS default for one push, shared by the pushes that run at once. */
    private static final int LFS_TRANSFERS = 8;
    // A share of a slow line can need more than the default 30 seconds to drain the send buffer, and Git LFS then sends
    // the object again. A much higher limit would hold the upload longer when a server stops answering.
    private static final int LFS_ACTIVITY_SECONDS = 60;
    // The remote did not answer which objects it needs, or could not be reached: no object of the backup was at fault.
    private static final Pattern NO_OBJECT_REFUSED = Pattern.compile("batch re(quest|sponse): |[a-z] \"https?://");
    private static final String DAMAGED_HERE = "The upload failed, and this backup is damaged on this computer: one of"
            + " its large files is missing or no longer holds what was backed up. Make a new backup to keep the world"
            + " as it is now. Verify shows which other backups are damaged.";
    // "Uploading LFS objects: 80% (4/5)" from the start of its line on: Git LFS also prints file names.
    private static final Pattern LFS_COUNT =
            Pattern.compile("(?:^|[\\r\\n])[^:(*\\r\\n]+: +\\d+% \\((\\d{1,9})/(\\d{1,9})\\)");
    private static final String REFUSE_MISSING = "lfs.allowincompletepush=false";
    /** A group holds the repository lock for all its new objects, so it stops growing before that takes long. */
    private static final long GROUP_BYTES = 64L * 1_024 * 1_024;
    private final GitRepository repository;
    private final WorldId worldId;
    private final GitLfsObjects lfs;
    private final GitSnapshotReader reader;

    GitRemote(GitRepository repository, WorldId worldId) {
        this.repository = repository;
        this.worldId = worldId;
        this.lfs = new GitLfsObjects(repository);
        this.reader = new GitSnapshotReader(repository, lfs);
    }

    record Branch(String refName, String commitId, BackupId backupId) {
    }

    record Branches(Optional<String> main, List<Branch> snapshots) {
        List<Branch> of(BackupId backupId) {
            return snapshots.stream().filter(branch -> branch.backupId().equals(backupId)).toList();
        }

        Map<BackupId, String> commits() {
            Map<BackupId, Set<String>> commits = snapshots.stream().collect(Collectors.groupingBy(
                    Branch::backupId, Collectors.mapping(Branch::commitId, Collectors.toSet())));
            return commits.entrySet().stream()
                    .filter(backup -> backup.getValue().size() == 1)
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, b -> b.getValue().iterator().next()));
        }
    }

    record Change(String refName, String expectedCommit, Optional<String> newCommit) {
        static Change delete(Branch branch) {
            return new Change(branch.refName(), branch.commitId(), Optional.empty());
        }

        static Change moveMain(String expectedCommit, String newCommit) {
            return new Change(MAIN, expectedCommit, Optional.of(newCommit));
        }
    }

    static String branchName(BackupId backupId, Instant committedAt) {
        return BRANCHES + TIMESTAMP.format(committedAt) + "-" + backupId;
    }

    static boolean isDated(Branch branch) {
        return branch.refName().startsWith(BRANCHES);
    }

    Branches branches() throws IOException, InterruptedException, GitStorageException {
        repository.connectRemote();
        String legacy = "refs/heads/worldarchive/" + worldId + "/";
        String listing = repository.network("ls-remote", "--refs", remoteName(), MAIN, BRANCHES + "*", legacy + "*");
        Optional<String> main = Optional.empty();
        List<Branch> snapshots = new ArrayList<>();
        for (String line : listing.lines().filter(line -> !line.isBlank()).toList()) {
            int tab = line.indexOf('\t');
            if (tab < 0) {
                throw new GitStorageException("The Git remote returned a malformed branch list");
            }
            String commit = GitRepository.objectId(line.substring(0, tab));
            String refName = line.substring(tab + 1);
            if (refName.equals(MAIN)) {
                main = Optional.of(commit);
            } else {
                backupOf(refName, legacy).ifPresent(id -> snapshots.add(new Branch(refName, commit, id)));
            }
        }
        return new Branches(main, snapshots);
    }

    private static Optional<BackupId> backupOf(String refName, String legacyPrefix) {
        Matcher dated = BRANCH.matcher(refName);
        String backup = dated.matches() ? dated.group(2)
                : refName.startsWith(legacyPrefix) ? refName.substring(legacyPrefix.length()) : "";
        try {
            return backup.isEmpty() ? Optional.empty() : Optional.of(BackupId.parse(backup));
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    private static Optional<Instant> datedTime(Branch branch) {
        Matcher dated = BRANCH.matcher(branch.refName());
        try {
            return dated.matches() ? Optional.of(Instant.from(TIMESTAMP.parse(dated.group(1)))) : Optional.empty();
        } catch (DateTimeException exception) {
            return Optional.empty();
        }
    }

    boolean uploadsOn(LocalDate day) {
        return switch (repository.settings().remoteUpload()) {
            case EVERY_BACKUP -> true;
            case ONLY_WITH_SYNC -> false;
            case ONCE_A_DAY -> !lastUpload().equals(Optional.of(uploadMark(day)));
        };
    }

    DestinationResult upload(GitSnapshot snapshot, boolean moveMain, LocalDate day) {
        return attempt(snapshot, Set.of(), day, () -> {
            Optional<String> mainLease = moveMain ? mainLease(branches().main()) : Optional.empty();
            repository.connectRemote();
            pushLfsObjects(snapshot, reader.read(snapshot).lfsObjects());
            publish(List.of(new Publication(snapshot, Optional.empty(), List.of())), snapshot, mainLease);
            return true;
        });
    }

    /** With {@code signIn}, which takes progress messages, Git may open its sign-in window once. */
    DestinationResult sync(GitSnapshot snapshot, List<GitSnapshot> local, LocalDate today,
            Optional<Consumer<String>> signIn) throws IOException, InterruptedException, GitStorageException {
        Set<GitLfsPointer> objects = reader.read(snapshot).lfsObjects();
        Upload upload = () -> {
            Branches branches = branches();
            Publication publication = publication(snapshot, branches);
            Optional<String> mainLease =
                    holdsNewer(branches, snapshot, local) ? Optional.empty() : mainLease(branches.main());
            pushLfsObjects(snapshot, objects);
            publish(List.of(publication), snapshot, mainLease);
            return !holds(branches, snapshot);
        };
        return attempt(snapshot, objects, today, signIn.isEmpty() ? upload : () -> {
            try {
                return upload.run();
            } catch (GitRemoteFailure failure) {
                if (!failure.needsSignIn() || !usesHttp()) {
                    throw failure;
                }
                signIn.get().accept("Waiting for the sign-in in Git's own window. If you do not see it, look behind"
                        + " the game.");
                signIn(snapshot, failure);
                signIn.get().accept("Uploading the Git snapshot");
                return upload.run();
            }
        });
    }

    // Git Credential Manager has no part in SSH.
    private boolean usesHttp() throws IOException, InterruptedException, GitStorageException {
        return repository.git("remote", "get-url", "--push", remoteName()).startsWith("http");
    }

    // A push asks for a sign-in also when the repository is public, and a dry one changes nothing on the remote.
    private void signIn(GitSnapshot snapshot, GitRemoteFailure before)
            throws InterruptedException, GitStorageException {
        GitCommandResult answer;
        try {
            answer = repository.signIn("push", "--dry-run", "--no-verify", remoteName(),
                    snapshot.refName() + ":" + branchName(snapshot.backupId(), snapshot.committedAt()));
        } catch (IOException ended) {
            LOGGER.warn("The sign-in to the Git remote of world {} ended: {}", worldId, SafeText.from(ended, "", 300));
            throw before;
        }
        // A dry push that is refused for its content did sign in.
        if (!answer.successful() && GitRemoteFailure.of(answer) instanceof GitRemoteFailure refused) {
            throw refused;
        }
    }

    /**
     * Uploads backups that share most of their objects with one listing and one push, and names each object once. The
     * first backup whose objects do not all arrive ends the group: it and the ones after it go through {@link #sync}.
     */
    GitGroupSync syncGroup(List<BackupId> backupIds, List<GitSnapshot> local, LocalDate today)
            throws IOException, InterruptedException {
        Map<BackupId, GitSnapshot> here =
                local.stream().collect(Collectors.toMap(GitSnapshot::backupId, snapshot -> snapshot));
        Map<GitSnapshot, Set<GitLfsPointer>> group = new LinkedHashMap<>();
        Set<GitLfsPointer> objects = new HashSet<>();
        Optional<BackupId> nextGroup = Optional.empty();
        long growth = 0;
        try {
            for (GitSnapshot snapshot : backupIds.stream().map(here::get).filter(Objects::nonNull).toList()) {
                Set<GitLfsPointer> added;
                try {
                    added = reader.read(snapshot).lfsObjects();
                } catch (GitStorageException unreadable) {
                    continue;
                }
                if (!lfs.lost(added).isEmpty() || hasParents(snapshot)) {
                    continue;
                }
                added.removeAll(objects);
                growth += group.isEmpty() ? 0 : added.stream().mapToLong(GitLfsPointer::size).sum();
                if (growth > GROUP_BYTES) {
                    nextGroup = Optional.of(snapshot.backupId());
                    break;
                }
                group.put(snapshot, added);
                objects.addAll(added);
            }
            if (group.size() < 2) {
                return new GitGroupSync(Set.of(), nextGroup);
            }
            List<GitSnapshot> uploaded = uploadGroup(group, local, today);
            return new GitGroupSync(
                    uploaded.stream().map(GitSnapshot::backupId).collect(Collectors.toUnmodifiableSet()), nextGroup);
        } catch (GitStorageException exception) {
            LOGGER.warn("Sync: {} backups of world {} could not be uploaded together, so each goes alone: {}",
                    group.size(), worldId, SafeText.from(exception, "", 512));
            return new GitGroupSync(Set.of(), nextGroup);
        }
    }

    private List<GitSnapshot> uploadGroup(
            Map<GitSnapshot, Set<GitLfsPointer>> group, List<GitSnapshot> local, LocalDate today)
            throws IOException, InterruptedException, GitStorageException {
        Branches branches = branches();
        List<GitSnapshot> complete = uploadObjects(group);
        if (complete.isEmpty()) {
            return complete;
        }
        List<Publication> publications = new ArrayList<>();
        for (GitSnapshot snapshot : complete) {
            publications.add(publication(snapshot, branches));
        }
        // Of two backups from the same second, the later one in the list takes main, as when each goes alone.
        GitSnapshot newest =
                complete.reversed().stream().max(Comparator.comparing(GitSnapshot::committedAt)).orElseThrow();
        publish(publications, newest,
                holdsNewer(branches, newest, local) ? Optional.empty() : mainLease(branches.main()));
        if (!complete.stream().allMatch(snapshot -> holds(branches, snapshot))) {
            recordUpload(today);
        }
        return complete;
    }

    // One backup after the other: a remote that runs full then holds the first ones whole, not a part of each.
    private List<GitSnapshot> uploadObjects(Map<GitSnapshot, Set<GitLfsPointer>> group)
            throws IOException, InterruptedException {
        List<GitSnapshot> complete = new ArrayList<>();
        for (Map.Entry<GitSnapshot, Set<GitLfsPointer>> backup : group.entrySet()) {
            try {
                if (refusedOf(backup.getValue()) > 0) {
                    throw new GitStorageException("Git LFS did not report every large file as uploaded");
                }
            } catch (GitStorageException | GitCommandTimeoutException exception) {
                LOGGER.warn("Sync: from backup {} on, the {} backups of world {} go alone: {}",
                        backup.getKey().backupId(), group.size(), worldId, SafeText.from(exception, "", 512));
                break;
            }
            complete.add(backup.getKey());
        }
        return complete;
    }

    /** A backup on its way to its branch. {@code oldNames} deletes the branches that hold its old form. */
    private record Publication(GitSnapshot snapshot, Optional<String> replacing, List<Change> oldNames) {
        String branch() {
            return branchName(snapshot.backupId(), snapshot.committedAt());
        }
    }

    private Publication publication(GitSnapshot snapshot, Branches branches)
            throws IOException, InterruptedException, GitStorageException {
        String name = branchName(snapshot.backupId(), snapshot.committedAt());
        Optional<String> replacing = Optional.empty();
        List<Change> oldNames = new ArrayList<>();
        for (Branch branch : branches.of(snapshot.backupId())) {
            if (branch.commitId().equals(snapshot.commitId()) || !holdsSameBackup(branch, snapshot.commitId())) {
                continue;
            }
            if (branch.refName().equals(name)) {
                replacing = Optional.of(branch.commitId());
            } else {
                // Left behind, an old-named branch would keep the old form beside the new one.
                oldNames.add(Change.delete(branch));
            }
        }
        return new Publication(snapshot, replacing, oldNames);
    }

    private static boolean holds(Branches branches, GitSnapshot snapshot) {
        return branches.of(snapshot.backupId()).stream()
                .anyMatch(branch -> branch.commitId().equals(snapshot.commitId()));
    }

    private static boolean holdsNewer(Branches branches, GitSnapshot snapshot, List<GitSnapshot> local) {
        Instant own = snapshot.committedAt().truncatedTo(ChronoUnit.SECONDS);
        Map<BackupId, Instant> here = new HashMap<>();
        local.forEach(other -> here.put(other.backupId(), other.committedAt()));
        return branches.snapshots().stream()
                .flatMap(branch -> datedTime(branch).or(() -> Optional.ofNullable(here.get(branch.backupId()))).stream())
                .anyMatch(time -> time.isAfter(own));
    }

    // What main must still be when it moves, "" for no main yet. Empty when main holds what this world did not write.
    private Optional<String> mainLease(Optional<String> main) throws InterruptedException {
        if (main.isEmpty()) {
            return Optional.of("");
        }
        try {
            if (wroteMain(main.get())) {
                return main;
            }
            LOGGER.warn("The main branch of world {}'s Git remote holds something else, so it stays as it is."
                    + " Backups go to their own branches.", worldId);
        } catch (IOException | GitStorageException exception) {
            LOGGER.warn("The main branch of world {}'s Git remote could not be read, so it stays as it is: {}",
                    worldId, SafeText.from(exception, "", 512));
        }
        return Optional.empty();
    }

    boolean wroteMain(String commit) throws IOException, InterruptedException, GitStorageException {
        GitCommandResult local = repository.result("cat-file", "commit", commit);
        String object = local.successful() ? local.standardOutput() : downloadMain(commit);
        int end = object.indexOf("\n\n");
        if (end < 0 || object.substring(0, end).lines().noneMatch(line -> line.startsWith(COMMITTER))) {
            return false;
        }
        String message = object.substring(end + 2);
        return message.startsWith("WorldArchive snapshot\n\nworld-id: " + worldId + "\n")
                || message.strip().equals(PLACEHOLDER);
    }

    // Goes to a throwaway repository: a shallow, partial fetch would change how this one reads its own history.
    private String downloadMain(String commit) throws IOException, InterruptedException, GitStorageException {
        Path folder = repository.temporaryFolder().resolve("main-" + UUID.randomUUID());
        String throwaway = "--git-dir=" + folder;
        String url = repository.settings().remoteUrl().orElseThrow();
        try {
            repository.git("-c", "core.longpaths=true", "init", "--bare", "--quiet", "--object-format=sha1",
                    folder.toString());
            repository.network(throwaway, "-c", "core.longpaths=true", "-c", "remote." + remoteName() + ".url=" + url,
                    "fetch", "--depth=1", "--filter=tree:0", "--no-tags", "--progress", remoteName(), MAIN);
            return repository.git(throwaway, "cat-file", "commit", commit);
        } finally {
            GitTemporaryFiles.deleteTree(folder);
        }
    }

    private interface Upload {
        /** Whether the remote took a backup that it did not have, which is what Once a day counts. */
        boolean run() throws IOException, InterruptedException, GitStorageException;
    }

    private DestinationResult attempt(
            GitSnapshot snapshot, Set<GitLfsPointer> objects, LocalDate day, Upload upload) {
        try {
            if (upload.run()) {
                recordUpload(day);
            }
            return DestinationResult.success(DestinationType.GIT, snapshot.refName()).withSync(SyncStatus.SYNCED);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return pending(snapshot, "The upload was cancelled");
        } catch (GitDamagedObjectException damage) {
            LOGGER.warn("Backup {} of world {} was not uploaded: {}", snapshot.backupId(), worldId, damage.getMessage());
            return damaged(snapshot, DAMAGED_HERE);
        } catch (IOException | GitStorageException exception) {
            String reason = SafeText.from(exception, "The upload failed", 700);
            LOGGER.warn("Backup {} of world {} was not uploaded: {}", snapshot.backupId(), worldId, reason);
            if (!lfs.lost(objects).isEmpty()) {
                return damaged(snapshot, DAMAGED_HERE + " The upload failed because: " + reason);
            }
            return exception instanceof GitRemoteFailure known
                    ? DestinationResult.pendingSync(
                            DestinationType.GIT, snapshot.refName(), known.afterUpload(COPY_IS_SAFE))
                    : pending(snapshot, reason);
        }
    }

    private static DestinationResult damaged(GitSnapshot snapshot, String message) {
        return DestinationResult.pendingSync(DestinationType.GIT, snapshot.refName(), message)
                .withSync(SyncStatus.FAILED);
    }

    // The cause comes first: a list of backups shows only the start.
    private static DestinationResult pending(GitSnapshot snapshot, String reason) {
        return DestinationResult.pendingSync(DestinationType.GIT, snapshot.refName(),
                reason + (reason.endsWith(".") ? " " : ". ") + COPY_IS_SAFE
                        + " Sync the backup to try the upload again.");
    }

    private Optional<String> lastUpload() {
        Path marker = repository.directory().resolve(LAST_UPLOAD);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            return Optional.of(AtomicFiles.readUtf8(marker, LAST_UPLOAD_BYTES));
        } catch (IOException exception) {
            LOGGER.warn("Git could not read when world {} last uploaded: {}", worldId, SafeText.from(exception, "", 512));
            return Optional.empty();
        }
    }

    private String uploadMark(LocalDate day) {
        return day + "\n" + repository.settings().remoteUrl().orElse("") + "\n";
    }

    private void recordUpload(LocalDate day) {
        try {
            AtomicFiles.writeUtf8(repository.directory().resolve(LAST_UPLOAD), uploadMark(day), LAST_UPLOAD_BYTES);
        } catch (IOException exception) {
            LOGGER.warn("Git could not record the upload of world {}: {}", worldId, SafeText.from(exception, "", 512));
        }
    }

    /** Pushes the branches, and main to the newest snapshot under its lease. Fails unless every branch is there. */
    private void publish(List<Publication> publications, GitSnapshot newest, Optional<String> mainLease)
            throws IOException, InterruptedException, GitStorageException {
        List<String> leases = new ArrayList<>();
        List<String> branches = new ArrayList<>();
        for (Publication publication : publications) {
            publication.replacing().ifPresent(commit ->
                    leases.add("--force-with-lease=" + publication.branch() + ":" + commit));
            branches.add(publication.snapshot().refName() + ":" + publication.branch());
        }
        List<String> branchesAndMain = new ArrayList<>(branches);
        // A "+" before the refspec would switch the lease off.
        mainLease.ifPresent(commit -> {
            leases.add("--force-with-lease=" + MAIN + ":" + commit);
            branchesAndMain.add(newest.refName() + ":" + MAIN);
        });
        GitCommandResult result = tryPush(leases, branchesAndMain);
        Map<String, Boolean> outcome = refOutcomes(result.standardOutput());
        if (outcome.get(MAIN) == Boolean.FALSE) {
            LOGGER.warn("The Git remote kept its main branch; it may be protected or have just changed. {}",
                    GitRepository.failureMessage(result));
            // A pre-receive hook that protects main refuses the whole push, so the branches go alone.
            if (!tookBranches(outcome, publications)) {
                result = tryPush(leases, branches);
                outcome = refOutcomes(result.standardOutput());
                // A host that limits the branches of one push may take main now, as it would after a single backup.
                if (publications.size() > 1 && tookBranches(outcome, publications)) {
                    GitCommandResult main = tryPush(leases, List.of(newest.refName() + ":" + MAIN));
                    if (!refOutcomes(main.standardOutput()).containsKey(MAIN)) {
                        throw GitRemoteFailure.of(main);
                    }
                }
            }
        }
        if (!tookBranches(outcome, publications)) {
            throw GitRemoteFailure.of(result);
        }
        List<Change> oldNames = publications.stream().flatMap(done -> done.oldNames().stream()).toList();
        if (!oldNames.isEmpty()) {
            change(oldNames);
        }
    }

    private static boolean tookBranches(Map<String, Boolean> outcome, List<Publication> publications) {
        return publications.stream().allMatch(publication -> outcome.get(publication.branch()) == Boolean.TRUE);
    }

    /**
     * Ends normally only when the remote has every object of the snapshot. A remote that checks what it receives refuses
     * a damaged object, often without a clear reason, so when it refused one, this computer's objects are read.
     */
    private void pushLfsObjects(GitSnapshot snapshot, Set<GitLfsPointer> objects)
            throws IOException, InterruptedException, GitStorageException {
        fetchLost(snapshot, objects);
        try {
            sendMissing(objects);
        } catch (GitStorageException failure) {
            if (!namesNoObject(failure)) {
                prove(objects, failure);
            }
            throw failure;
        }
        if (hasParents(snapshot)) {
            pushHistory(snapshot);
        }
    }

    void sendMissing(Set<GitLfsPointer> objects) throws IOException, InterruptedException, GitStorageException {
        // A remote that is a folder would replace its good file with a part under the full name.
        if (!lfs.lost(objects).isEmpty()) {
            throw new GitStorageException("A large file of this backup is missing or cut short on this computer, so"
                    + " nothing was sent to the Git remote. Try again");
        }
        int refused = refusedOf(objects);
        if (refused > 0) {
            throw new GitStorageException("The Git remote did not take " + refused + " of " + objects.size()
                    + " large files, so the backup is not complete there. Check the remote's limits and its log");
        }
    }

    /** Only an object that comes back from the remote proves that the remote has it. */
    void fetchLost(GitSnapshot snapshot, Set<GitLfsPointer> objects)
            throws IOException, InterruptedException, GitStorageException {
        List<GitLfsPointer> lost = lfs.lost(objects);
        if (lost.isEmpty()) {
            return;
        }
        GitRepository.requireFreeSpace(repository.directory(),
                lost.stream().mapToLong(GitLfsPointer::size).sum(), "download");
        try {
            lfs.downloading(() -> {
                fetchLfsObjects(snapshot.commitId());
                return null;
            });
        } catch (GitStorageException failure) {
            if (namesNoObject(failure)) {
                throw failure;
            }
            LOGGER.warn("Git could not fetch the large files that backup {} lost: {}",
                    snapshot.backupId(), SafeText.from(failure, "", 512));
        }
        for (GitLfsPointer object : lost) {
            lfs.copyTo(object, OutputStream.nullOutputStream());
        }
    }

    private static boolean namesNoObject(GitStorageException failure) {
        return NO_OBJECT_REFUSED.matcher(failure.getMessage()).find();
    }

    private void prove(Set<GitLfsPointer> objects, GitStorageException failure)
            throws InterruptedException, GitStorageException {
        try {
            ParallelWork.<GitLfsPointer, GitStorageException>forEach(objects, ParallelWork.CPU_WORKERS,
                    object -> lfs.copyTo(object, OutputStream.nullOutputStream()));
        } catch (IOException unreadable) {
            failure.addSuppressed(unreadable);
        }
    }

    /**
     * Up to 0.3.1 a snapshot had the one before it as parent, and a host may refuse a branch whose older commits point
     * at unknown objects. What an earlier backup lost does not count against this one. By default Git LFS ends at an
     * object that is missing on both sides, and hangs when there are hundreds of others.
     */
    private void pushHistory(GitSnapshot snapshot) throws IOException, InterruptedException {
        try {
            repository.uploadLfs(GitCommand.Input.NONE,
                    "-c", "lfs.allowincompletepush=true", "lfs", "push", remoteName(), snapshot.refName());
        } catch (GitStorageException exception) {
            LOGGER.warn("Not every large file of the backups before {} of world {} was uploaded: {}",
                    snapshot.backupId(), worldId, SafeText.from(exception, "", 512));
        }
    }

    /**
     * Names every object to the remote, so one that it lost is sent again, and returns how many Git LFS did not count
     * as done: it also exits with success when the remote refuses an object with HTTP 422. A push by ref would leave out
     * what Git believes the remote has.
     */
    private int refusedOf(Set<GitLfsPointer> objects) throws IOException, InterruptedException, GitStorageException {
        List<String> ids = objects.stream().map(GitLfsPointer::sha256).distinct().sorted().toList();
        int pushes = ids.size() <= LFS_BATCH * LFS_PUSHES ? 1 : LFS_PUSHES;
        try {
            return refusedOf(ids, Math.ceilDiv(ids.size(), pushes), true);
        } catch (GitStorageException exception) {
            if (!exception.getMessage().contains("unknown flag: --stdin")) {
                throw exception;
            }
            // Before 3.3 Git LFS takes object IDs only as arguments, and Windows limits how long those may be.
            return refusedOf(ids, LFS_BATCH, false);
        }
    }

    private int refusedOf(List<String> ids, int shareSize, boolean stdin)
            throws IOException, InterruptedException, GitStorageException {
        List<List<String>> shares = new ArrayList<>();
        for (int start = 0; start < ids.size(); start += shareSize) {
            shares.add(ids.subList(start, Math.min(start + shareSize, ids.size())));
        }
        List<String> command = new ArrayList<>(List.of("-c", REFUSE_MISSING));
        // A single push keeps the player's own settings.
        if (shares.size() > 1) {
            command.addAll(List.of("-c", "lfs.concurrenttransfers=" + LFS_TRANSFERS / LFS_PUSHES,
                    "-c", "lfs.activitytimeout=" + LFS_ACTIVITY_SECONDS));
        }
        command.addAll(List.of("lfs", "push", "--object-id", remoteName()));
        AtomicInteger refused = new AtomicInteger();
        ParallelWork.<List<String>, GitStorageException>forEach(shares, LFS_PUSHES, share -> {
            List<String> arguments = new ArrayList<>(command);
            arguments.addAll(stdin ? List.of("--stdin") : share);
            GitCommand.Input input =
                    stdin ? GitCommand.Input.utf8(String.join("\n", share) + "\n") : GitCommand.Input.NONE;
            LfsCount count = lastCount(repository.uploadLfs(input, arguments.toArray(String[]::new)));
            refused.addAndGet(count.total() == share.size() ? share.size() - count.done() : share.size());
        });
        return refused.get();
    }

    private record LfsCount(int done, int total) {
    }

    // The report repeats its line as it goes on; the last count is the result. Without one there was nothing to send.
    private static LfsCount lastCount(String report) {
        return LFS_COUNT.matcher(report).results().reduce((_, last) -> last)
                .map(last -> new LfsCount(Integer.parseInt(last.group(1)), Integer.parseInt(last.group(2))))
                .orElse(new LfsCount(0, 0));
    }

    private boolean hasParents(GitSnapshot snapshot) throws IOException, InterruptedException, GitStorageException {
        return !repository.git("rev-parse", snapshot.commitId() + "^@").isBlank();
    }

    private GitCommandResult tryPush(List<String> leases, List<String> refspecs)
            throws IOException, InterruptedException {
        List<String> arguments = new ArrayList<>(List.of("push", "--porcelain", "--no-verify", "--progress"));
        arguments.addAll(leases);
        arguments.add(remoteName());
        arguments.addAll(refspecs);
        return repository.networkResult(arguments.toArray(String[]::new));
    }

    private static Map<String, Boolean> refOutcomes(String porcelain) {
        Map<String, Boolean> outcomes = new HashMap<>();
        for (String line : porcelain.lines().toList()) {
            String[] fields = line.split("\t");
            if (fields.length >= 2 && fields[0].length() == 1 && fields[1].contains(":")) {
                outcomes.put(fields[1].substring(fields[1].indexOf(':') + 1), !fields[0].equals("!"));
            }
        }
        return outcomes;
    }

    String fetch(Branch branch, String privateRef) throws IOException, InterruptedException, GitStorageException {
        repository.connectRemote();
        repository.network("fetch", "--no-tags", "--no-write-fetch-head", "--progress", remoteName(),
                "+" + branch.refName() + ":" + privateRef);
        return repository.resolve(privateRef)
                .orElseThrow(() -> new GitStorageException("The Git remote did not send the backup"));
    }

    static String temporaryRef() {
        return "refs/worldarchive/fetch/" + UUID.randomUUID();
    }

    boolean holdsSameBackup(Branch branch, String localCommit)
            throws IOException, InterruptedException, GitStorageException {
        Optional<String> local = sourceIdentity(localCommit);
        if (local.isEmpty()) {
            return false;
        }
        String privateRef = temporaryRef();
        try {
            String fetched = fetch(branch, privateRef);
            return fetched.equals(branch.commitId()) && sourceIdentity(fetched).equals(local);
        } finally {
            repository.deleteRef(privateRef);
        }
    }

    private Optional<String> sourceIdentity(String commit)
            throws IOException, InterruptedException, GitStorageException {
        String object = repository.git("cat-file", "commit", commit);
        int message = object.indexOf("\n\n");
        return message < 0
                ? Optional.empty()
                : object.substring(message + 2).lines()
                        .filter(line -> line.startsWith(SOURCE_IDENTITY))
                        .map(line -> line.substring(SOURCE_IDENTITY.length()))
                        .filter(GitRepository::isSha256)
                        .findFirst();
    }

    void fetchLfsObjects(String commit) throws IOException, InterruptedException, GitStorageException {
        repository.connectRemote();
        repository.network("lfs", "fetch", remoteName(), commit);
    }

    void change(List<Change> changes) throws IOException, InterruptedException, GitStorageException {
        List<String> arguments =
                new ArrayList<>(List.of("push", "--atomic", "--porcelain", "--no-verify", "--progress"));
        changes.forEach(change ->
                arguments.add("--force-with-lease=" + change.refName() + ":" + change.expectedCommit()));
        arguments.add(remoteName());
        changes.forEach(change ->
                arguments.add(change.newCommit().orElse("") + ":" + change.refName()));
        repository.connectRemote();
        repository.network(arguments.toArray(String[]::new));
    }

    private String remoteName() {
        return repository.settings().remoteName();
    }
}
