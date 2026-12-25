package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.SafeText;
import java.io.IOException;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Proves for a cleanup that the remote can give backups back once their local copies are gone. It sends large files
 * that the remote lost, but it changes no branch there and leaves no snapshot here. A server is believed when it says
 * that it holds a large file whose good copy is on this computer; every other file has to come back from it.
 */
final class GitRemoteProof {
    private static final String GONE = "The Git remote no longer has this backup.";
    private final GitWorldRepository world;
    private final GitRemote remote;
    private final Set<GitLfsPointer> confirmed = new HashSet<>();
    private Optional<GitSnapshotReader.Contents> proven = Optional.empty();
    private final Map<BackupManifest, GitRemote.Branch> provenBranches = new HashMap<>();
    private boolean downloaded;

    GitRemoteProof(GitWorldRepository world, GitRemote remote) {
        this.world = world;
        this.remote = remote;
    }

    Map<BackupId, GitVerification> prove(List<BackupManifest> backups)
            throws IOException, InterruptedException, GitStorageException {
        Map<BackupId, GitVerification> results = new HashMap<>();
        GitRemote.Branches branches = branches();
        List<GitSnapshot> local = world.snapshots();
        try {
            for (BackupManifest backup : backups) {
                try {
                    prove(backup, branches, local);
                } catch (GitCommandTimeoutException silence) {
                    // The time limit is minutes long, so the remaining backups do not wait for this remote as well.
                    backups.forEach(waiting -> results.putIfAbsent(waiting.backupId(), failed(silence)));
                    break;
                } catch (IOException | GitStorageException failure) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException("The check of the Git remote was cancelled");
                    }
                    // A failed check may have set aside an object that the last proven backup shares.
                    proven = Optional.empty();
                    results.put(backup.backupId(), failed(failure));
                }
            }
            if (!provenBranches.isEmpty()) {
                // A download can take hours, and another computer can delete a backup in that time.
                GitRemote.Branches now = branches();
                provenBranches.forEach((backup, branch) -> results.put(backup.backupId(),
                        restorable(now, backup).filter(branch::equals).isPresent()
                                ? GitVerification.verified(backup)
                                : GitVerification.failed(GONE)));
            }
        } finally {
            if (downloaded) {
                GitRepository.uninterruptibly(() -> {
                    world.compactQuietly();
                    return null;
                });
            }
        }
        return results;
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

    /** The branch that a restore takes. */
    private static Optional<GitRemote.Branch> restorable(GitRemote.Branches branches, BackupManifest backup) {
        return branches.of(backup.backupId()).stream().findFirst();
    }

    private void prove(BackupManifest backup, GitRemote.Branches branches, List<GitSnapshot> local)
            throws IOException, InterruptedException, GitStorageException {
        GitRemote.Branch branch = restorable(branches, backup).orElseThrow(() -> new GitStorageException(GONE));
        if (local.stream().anyMatch(snapshot -> snapshot.commitId().equals(branch.commitId()))) {
            proveCommit(backup, branch.commitId());
            provenBranches.put(backup, branch);
            return;
        }
        String privateRef = GitRemote.temporaryRef();
        downloaded = true;
        try {
            String commit = remote.fetch(branch, privateRef);
            proveCommit(backup, commit);
            provenBranches.put(backup, new GitRemote.Branch(branch.refName(), commit, branch.backupId()));
        } finally {
            world.repository().deleteRef(privateRef);
        }
    }

    private void proveCommit(BackupManifest backup, String commit)
            throws IOException, InterruptedException, GitStorageException {
        GitSnapshot snapshot = new GitSnapshot(backup.worldId(), backup.backupId(),
                GitSnapshot.refName(backup.worldId(), backup.backupId()), commit,
                backup.createdAt().truncatedTo(ChronoUnit.SECONDS));
        Set<GitLfsPointer> objects = world.reader().read(snapshot).lfsObjects();
        downloaded |= !remote.lost(objects).isEmpty();
        try {
            remote.fetchLost(snapshot, objects);
        } catch (GitDamagedObjectException missing) {
            throw new GitStorageException("A large file of this backup is missing or damaged on the Git remote and is"
                    + " not on this computer.", missing);
        }
        // All objects are read here before any is sent, so a damaged one is never what repairs the remote.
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
        objects.removeAll(confirmed);
        remote.sendMissing(objects);
        confirmed.addAll(objects);
    }

    private static GitVerification failed(Exception failure) {
        return GitVerification.failed(SafeText.from(failure, "Git failed", 1_024));
    }
}
