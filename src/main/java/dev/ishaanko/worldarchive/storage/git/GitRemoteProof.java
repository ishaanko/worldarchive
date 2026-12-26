package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.SafeText;
import java.io.IOException;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Shows for a cleanup that the remote can give backups back once their local copies are gone. It sends large files that
 * the remote lost, but it changes no branch there and leaves no snapshot here; what it downloads stays until the next
 * compaction. A server is believed about what is also on this computer: a large file that it says it holds, and the
 * small Git objects of a commit that it lists.
 */
final class GitRemoteProof {
    private static final String GONE = "The Git remote no longer has this backup.";
    private final GitWorldRepository world;
    private final GitRemote remote;
    private Optional<GitSnapshotReader.Contents> proven = Optional.empty();

    GitRemoteProof(GitWorldRepository world, GitRemote remote) {
        this.world = world;
        this.remote = remote;
    }

    /** Reads each backup in full, after a download of what is not on this computer. */
    GitRemoteProofResult prove(List<BackupManifest> backups)
            throws IOException, InterruptedException, GitStorageException {
        Map<BackupId, GitProvenCopy> copies = new HashMap<>();
        Map<BackupId, String> problems = new HashMap<>();
        GitRemote.Branches branches = branches();
        List<GitSnapshot> local = world.snapshots();
        for (BackupManifest backup : backups) {
            try {
                copies.put(backup.backupId(), prove(backup, branches, local));
            } catch (GitCommandTimeoutException silence) {
                // The time limit is minutes long, so the remaining backups do not wait for this remote as well.
                String reason = reason(silence);
                backups.stream().map(BackupManifest::backupId).filter(waiting -> !copies.containsKey(waiting))
                        .forEach(waiting -> problems.putIfAbsent(waiting, reason));
                break;
            } catch (IOException | GitStorageException failure) {
                // A failed check may have set aside an object that the last proven backup shares.
                proven = Optional.empty();
                problems.put(backup.backupId(), reason(failure));
            }
        }
        return new GitRemoteProofResult(copies, problems);
    }

    /** Why the remote does not have some of the proven copies any more. The branches are listed last. */
    Map<BackupId, String> confirm(Map<BackupId, GitProvenCopy> copies) throws InterruptedException {
        Map<BackupId, String> problems = new HashMap<>();
        try {
            sendMissing(copies, problems);
            GitRemote.Branches now = branches();
            copies.forEach((backupId, copy) -> {
                if (restorable(now, backupId).filter(branch -> branch.commitId().equals(copy.commitId())).isEmpty()) {
                    problems.putIfAbsent(backupId, GONE);
                }
            });
        } catch (IOException | GitStorageException unreachable) {
            String reason = reason(unreachable);
            copies.keySet().forEach(backupId -> problems.putIfAbsent(backupId, reason));
        }
        return problems;
    }

    // One question for all of them. Only when it fails is each backup asked for, to find the ones that it is about.
    private void sendMissing(Map<BackupId, GitProvenCopy> copies, Map<BackupId, String> problems)
            throws IOException, InterruptedException, GitStorageException {
        try {
            remote.sendMissing(copies.values().stream().flatMap(copy -> copy.largeFiles().stream())
                    .collect(Collectors.toSet()));
        } catch (GitCommandTimeoutException silence) {
            throw silence;
        } catch (IOException | GitStorageException refused) {
            for (Map.Entry<BackupId, GitProvenCopy> copy : copies.entrySet()) {
                try {
                    remote.sendMissing(copy.getValue().largeFiles());
                } catch (GitCommandTimeoutException silence) {
                    throw silence;
                } catch (IOException | GitStorageException failure) {
                    problems.put(copy.getKey(), reason(failure));
                }
            }
        }
    }

    /** The branch that a restore takes. */
    private static Optional<GitRemote.Branch> restorable(GitRemote.Branches branches, BackupId backupId) {
        return branches.of(backupId).stream().findFirst();
    }

    private GitRemote.Branches branches() throws InterruptedException, GitStorageException {
        try {
            return remote.branches();
        } catch (GitRemoteFailure known) {
            throw known;
        } catch (IOException | GitStorageException unreachable) {
            throw new GitStorageException("The Git remote could not be reached (" + SafeText.from(unreachable, "no answer",
                    300) + "). Connect to the network and review cleanup again.", unreachable);
        }
    }

    private GitProvenCopy prove(BackupManifest backup, GitRemote.Branches branches, List<GitSnapshot> local)
            throws IOException, InterruptedException, GitStorageException {
        GitRemote.Branch branch = restorable(branches, backup.backupId())
                .orElseThrow(() -> new GitStorageException(GONE));
        if (local.stream().anyMatch(snapshot -> snapshot.commitId().equals(branch.commitId()))) {
            return proveCommit(backup, branch.commitId());
        }
        String privateRef = GitRemote.temporaryRef();
        try {
            return proveCommit(backup, remote.fetch(branch, privateRef));
        } finally {
            world.repository().deleteRef(privateRef);
        }
    }

    private GitProvenCopy proveCommit(BackupManifest backup, String commit)
            throws IOException, InterruptedException, GitStorageException {
        GitSnapshot snapshot = new GitSnapshot(backup.worldId(), backup.backupId(),
                GitSnapshot.refName(backup.worldId(), backup.backupId()), commit,
                backup.createdAt().truncatedTo(ChronoUnit.SECONDS));
        Set<GitLfsPointer> objects = world.reader().read(snapshot).lfsObjects();
        try {
            remote.fetchLost(snapshot, objects);
        } catch (GitDamagedObjectException missing) {
            throw new GitStorageException("A large file of this backup is missing or damaged on the Git remote and is"
                    + " not on this computer.", missing);
        }
        // Every object is read here before confirm() may send it, so a damaged one is never what repairs the remote.
        try {
            GitSnapshotReader.Contents contents = proven.isPresent()
                    ? world.reader().verifyAfter(proven.get(), snapshot)
                    : world.reader().verify(snapshot, GitSnapshotReader.LfsCheck.CONTENT);
            GitWorldRepository.requireExpected(contents, backup);
            proven = Optional.of(contents);
        } catch (GitStorageException damaged) {
            throw new GitStorageException("Its files could not be read back. Verify this backup, then review cleanup"
                    + " again. " + damaged.getMessage(), damaged);
        }
        return new GitProvenCopy(commit, objects);
    }

    private static String reason(Exception failure) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("The check of the Git remote was cancelled");
        }
        return SafeText.from(failure, "Git failed", 1_024);
    }
}
