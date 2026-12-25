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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GitRemote {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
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
    private final GitRepository repository;
    private final WorldId worldId;

    GitRemote(GitRepository repository, WorldId worldId) {
        this.repository = repository;
        this.worldId = worldId;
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
        return attempt(snapshot, day, () -> push(snapshot,
                moveMain ? mainLease(branches().main()) : Optional.empty(), Optional.empty()));
    }

    DestinationResult sync(GitSnapshot snapshot, List<GitSnapshot> local, LocalDate today) {
        return attempt(snapshot, today, () -> {
            Branches branches = branches();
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
            Optional<String> mainLease =
                    holdsNewer(branches, snapshot, local) ? Optional.empty() : mainLease(branches.main());
            push(snapshot, mainLease, replacing);
            if (!oldNames.isEmpty()) {
                change(oldNames);
            }
        });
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

    private boolean wroteMain(String commit) throws IOException, InterruptedException, GitStorageException {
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
        void run() throws IOException, InterruptedException, GitStorageException;
    }

    private DestinationResult attempt(GitSnapshot snapshot, LocalDate day, Upload upload) {
        try {
            upload.run();
            recordUpload(day);
            return DestinationResult.success(DestinationType.GIT, snapshot.refName()).withSync(SyncStatus.SYNCED);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return pending(snapshot, "the upload was cancelled");
        } catch (IOException | GitStorageException exception) {
            return pending(snapshot, SafeText.from(exception, "the upload failed", 900));
        }
    }

    private static DestinationResult pending(GitSnapshot snapshot, String reason) {
        return DestinationResult.pendingSync(DestinationType.GIT, snapshot.refName(),
                "This computer's Git copy is safe; " + reason + ". Sync the backup to try the upload again.");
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

    private void push(GitSnapshot snapshot, Optional<String> mainLease, Optional<String> replacing)
            throws IOException, InterruptedException, GitStorageException {
        repository.connectRemote();
        pushLfsObjects(snapshot);
        String branch = branchName(snapshot.backupId(), snapshot.committedAt());
        String branchRefspec = snapshot.refName() + ":" + branch;
        List<String> lease = new ArrayList<>();
        replacing.ifPresent(commit -> lease.add("--force-with-lease=" + branch + ":" + commit));
        // A "+" before the refspec would switch the lease off.
        mainLease.ifPresent(commit -> lease.add("--force-with-lease=" + MAIN + ":" + commit));
        GitCommandResult result = mainLease.isPresent()
                ? tryPush(lease, branchRefspec, snapshot.refName() + ":" + MAIN)
                : tryPush(lease, branchRefspec);
        Map<String, Boolean> outcome = refOutcomes(result.standardOutput());
        if (outcome.get(MAIN) == Boolean.FALSE) {
            LOGGER.warn("The Git remote kept its main branch; it may be protected or have just changed. {}",
                    GitRepository.failureMessage(result));
            // A pre-receive hook that protects main refuses the whole push, so the branch goes alone.
            if (outcome.get(branch) != Boolean.TRUE) {
                result = tryPush(lease, branchRefspec);
                outcome = refOutcomes(result.standardOutput());
            }
        }
        if (outcome.get(branch) != Boolean.TRUE) {
            throw new GitStorageException(GitRepository.failureMessage(result));
        }
    }

    /** Names every object to the remote, so one that it lost is sent again. */
    private void pushLfsObjects(GitSnapshot snapshot) throws IOException, InterruptedException, GitStorageException {
        List<String> objects = completeLfsObjects(snapshot);
        // Up to 0.3.1 a snapshot had the one before it as parent; only a push of the ref also sends that one's objects.
        if (objects.size() <= LFS_BATCH * LFS_PUSHES || hasParents(snapshot)) {
            repository.network("lfs", "push", remoteName(), snapshot.refName());
            return;
        }
        int share = Math.ceilDiv(objects.size(), LFS_PUSHES);
        List<List<String>> shares = new ArrayList<>();
        for (int start = 0; start < objects.size(); start += share) {
            shares.add(objects.subList(start, Math.min(start + share, objects.size())));
        }
        String transfers = "lfs.concurrenttransfers=" + LFS_TRANSFERS / LFS_PUSHES;
        String patience = "lfs.activitytimeout=" + LFS_ACTIVITY_SECONDS;
        try {
            ParallelWork.<List<String>, GitStorageException>forEach(shares, LFS_PUSHES, ids ->
                    repository.network(GitCommand.Input.utf8(String.join("\n", ids) + "\n"),
                            "-c", transfers, "-c", patience, "lfs", "push", "--object-id", remoteName(), "--stdin"));
        } catch (GitStorageException exception) {
            // An older Git LFS takes object IDs only as arguments, and Windows limits how long those may be.
            if (!exception.getMessage().contains("unknown flag: --stdin")) {
                throw exception;
            }
            repository.network("lfs", "push", remoteName(), snapshot.refName());
        }
    }

    private boolean hasParents(GitSnapshot snapshot) throws IOException, InterruptedException, GitStorageException {
        return !repository.git("rev-parse", snapshot.commitId() + "^@").isBlank();
    }

    /**
     * Nothing unless every object is here in full: a push by object ID would send one that was cut short, while a push
     * of the snapshot refuses it.
     */
    private List<String> completeLfsObjects(GitSnapshot snapshot) throws IOException, InterruptedException {
        try {
            GitSnapshotReader.Contents contents = new GitSnapshotReader(repository, new GitLfsObjects(repository))
                    .verify(snapshot, GitSnapshotReader.LfsCheck.SIZE);
            return Stream.concat(contents.lfsFiles().values().stream(),
                            contents.regions().stream().flatMap(region -> region.buckets().values().stream()))
                    .map(GitLfsPointer::sha256)
                    .distinct()
                    .sorted()
                    .toList();
        } catch (GitStorageException incomplete) {
            return List.of();
        }
    }

    private GitCommandResult tryPush(List<String> lease, String... refspecs) throws IOException, InterruptedException {
        List<String> arguments = new ArrayList<>(List.of("push", "--porcelain", "--no-verify", "--progress"));
        arguments.addAll(lease);
        arguments.add(remoteName());
        arguments.addAll(List.of(refspecs));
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
