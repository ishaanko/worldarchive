package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.support.AtomicFiles;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One world's remote: its backup branches, when backups upload to it, and {@code main}. */
final class GitRemote {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");

    // Remote backups depend on these branch names, so they never change. main follows the newest backup.
    private static final String MAIN = "refs/heads/main";

    private static final String BRANCHES = "refs/heads/backups/";

    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("uuuu-MM-dd/HH-mm-ss'Z'").withZone(ZoneOffset.UTC);

    private static final Pattern BRANCH =
            Pattern.compile(BRANCHES + "(\\d{4}-\\d{2}-\\d{2}/\\d{2}-\\d{2}-\\d{2}Z)-([0-9a-f-]{36})");

    private static final String SOURCE_IDENTITY = "source-identity: ";

    // Holds the local day of the last upload and the remote it went to, for RemoteUpload.ONCE_A_DAY.
    private static final String LAST_UPLOAD = "worldarchive/last-upload";

    private static final int LAST_UPLOAD_BYTES = 4_096;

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

        /** Each backup's commit, for every backup whose branches agree on one commit. */
        Map<BackupId, String> commits() {
            Map<BackupId, Set<String>> commits = snapshots.stream().collect(Collectors.groupingBy(
                    Branch::backupId, Collectors.mapping(Branch::commitId, Collectors.toSet())));
            return commits.entrySet().stream()
                    .filter(backup -> backup.getValue().size() == 1)
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, b -> b.getValue().iterator().next()));
        }
    }

    /** A change of one remote branch: moved to a commit, or deleted when the commit is empty. */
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
        // Versions 0.1.0 to 0.1.3 named a branch worldarchive/<world id>/<backup id>.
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

    /** Whether a backup made on {@code day} uploads on its own, by the upload setting. */
    boolean uploadsOn(LocalDate day) {
        return switch (repository.settings().remoteUpload()) {
            case EVERY_BACKUP -> true;
            case ONLY_WITH_SYNC -> false;
            case ONCE_A_DAY -> !lastUpload().equals(Optional.of(uploadMark(day)));
        };
    }

    /** Uploads a new snapshot and records the day; a failed or cancelled upload leaves it pending. */
    DestinationResult upload(GitSnapshot snapshot, boolean moveMain, LocalDate day) {
        return attempt(snapshot, day, () -> push(snapshot, moveMain, Optional.empty()));
    }

    /**
     * Uploads a backup the player syncs. A branch holding the same backup in its old form, as after a
     * conversion here, is replaced; one holding anything else is left, and the remote refuses the upload.
     */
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
            push(snapshot, !holdsNewer(branches, snapshot, local), replacing);
            if (!oldNames.isEmpty()) {
                change(oldNames);
            }
        });
    }

    /**
     * A newer backup that never uploaded does not count, and one deleted here still does. An old-named
     * branch has no time of its own, so this computer's snapshot supplies it.
     */
    private static boolean holdsNewer(Branches branches, GitSnapshot snapshot, List<GitSnapshot> local) {
        Instant own = snapshot.committedAt().truncatedTo(ChronoUnit.SECONDS);
        Map<BackupId, Instant> here = new HashMap<>();
        local.forEach(other -> here.put(other.backupId(), other.committedAt()));
        return branches.snapshots().stream()
                .flatMap(branch -> datedTime(branch).or(() -> Optional.ofNullable(here.get(branch.backupId()))).stream())
                .anyMatch(time -> time.isAfter(own));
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

    /** Empty when there is no marker or it cannot be read, so the backup uploads. */
    private Optional<String> lastUpload() {
        Path marker = repository.directory().resolve(LAST_UPLOAD);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            return Optional.of(AtomicFiles.readUtf8(marker, LAST_UPLOAD_BYTES));
        } catch (IOException exception) {
            LOGGER.warn("Git could not read when world {} last uploaded: {}", worldId, exception.toString());
            return Optional.empty();
        }
    }

    // The remote is part of the mark, so a new remote gets the next backup even on a day the old one had one.
    private String uploadMark(LocalDate day) {
        return day + "\n" + repository.settings().remoteUrl().orElse("") + "\n";
    }

    private void recordUpload(LocalDate day) {
        try {
            AtomicFiles.writeUtf8(repository.directory().resolve(LAST_UPLOAD), uploadMark(day), LAST_UPLOAD_BYTES);
        } catch (IOException exception) {
            LOGGER.warn("Git could not record the upload of world {}: {}", worldId, exception.toString());
        }
    }

    /**
     * Uploads the LFS objects, then the branch and, when asked, {@code main} in the same push, so a new
     * remote makes it the default branch. Only the branch must arrive: {@code main} may be protected.
     *
     * @param replacing the commit the remote's branch holds when it is to be replaced, which the push leases
     */
    private void push(GitSnapshot snapshot, boolean moveMain, Optional<String> replacing)
            throws IOException, InterruptedException, GitStorageException {
        repository.connectRemote();
        repository.network("lfs", "push", remoteName(), snapshot.refName());
        String branch = branchName(snapshot.backupId(), snapshot.committedAt());
        String branchRefspec = snapshot.refName() + ":" + branch;
        List<String> lease = replacing.map(commit -> List.of("--force-with-lease=" + branch + ":" + commit))
                .orElse(List.of());
        GitCommandResult result = moveMain
                ? tryPush(lease, branchRefspec, "+" + snapshot.refName() + ":" + MAIN)
                : tryPush(lease, branchRefspec);
        Map<String, Boolean> outcome = refOutcomes(result.standardOutput());
        if (outcome.get(MAIN) == Boolean.FALSE) {
            LOGGER.warn("The Git remote kept its main branch; it may be protected. {}",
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

    /** Fetches one remote branch into a private ref, without LFS objects, and returns its commit. */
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

    /**
     * Whether a remote branch holds the local commit's backup in another form, such as before a
     * conversion: both commit messages carry the same {@code source-identity}, which binds one manifest.
     */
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

    /** One atomic push that leases every branch, so a refused or moved branch leaves all as they were. */
    void change(List<Change> changes) throws IOException, InterruptedException, GitStorageException {
        List<String> arguments =
                new ArrayList<>(List.of("push", "--atomic", "--porcelain", "--no-verify", "--progress"));
        changes.forEach(change ->
                arguments.add("--force-with-lease=" + change.refName() + ":" + change.expectedCommit()));
        arguments.add(remoteName());
        changes.forEach(change ->
                arguments.add(change.newCommit().map(commit -> "+" + commit).orElse("") + ":" + change.refName()));
        repository.connectRemote();
        repository.network(arguments.toArray(String[]::new));
    }

    private String remoteName() {
        return repository.settings().remoteName();
    }
}
