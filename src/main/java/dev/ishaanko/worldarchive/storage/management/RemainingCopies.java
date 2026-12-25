package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitRemoteProofResult;
import dev.ishaanko.worldarchive.storage.git.GitSnapshot;
import dev.ishaanko.worldarchive.storage.git.GitVerification;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.zip.ZipVerification;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

// The copies that the deletions of one cleanup rely on. Proving reads them in full, which can take hours. Confirming
// only looks whether each is still the copy that was read, so it can run right before the first deletion.
final class RemainingCopies {
    private static final int REASON_LENGTH = 700;
    private static final String NO_ANSWER = "There was no answer.";
    private static final String CHANGED = " of this backup changed or disappeared during the cleanup, so nothing of this"
            + " backup was deleted. Review cleanup again.";
    private static final String GONE =
            "The Git remote no longer has this backup, so nothing of it was deleted. Review cleanup again.";
    private static final String UNCONFIRMED = "The copy on the Git remote could not be confirmed as complete, so nothing"
            + " of this backup was deleted. ";
    private final WorldGitSnapshotStore git;
    private final Snapshot snapshot;
    private final WorldId worldId;
    private final BackupId safetyFloor;
    private final Map<BackupId, ZipState> zips = new HashMap<>();
    private final Map<BackupId, String> localCommits = new HashMap<>();
    private final Map<BackupId, String> remoteCommits = new HashMap<>();

    RemainingCopies(WorldGitSnapshotStore git, Snapshot snapshot, BackupId safetyFloor) {
        this.git = git;
        this.snapshot = snapshot;
        this.worldId = snapshot.world().worldId();
        this.safetyFloor = safetyFloor;
    }

    private record ZipState(Path archive, long bytes, FileTime modified) {
        static ZipState of(Path archive) throws IOException {
            BasicFileAttributes file =
                    Files.readAttributes(archive, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return new ZipState(archive, file.size(), file.lastModifiedTime());
        }

        boolean unchanged() {
            try {
                return equals(of(archive));
            } catch (IOException gone) {
                return false;
            }
        }
    }

    // Which copy the preview promised to keep.
    private enum Kind {
        NONE, ZIP, LOCAL_GIT, REMOTE
    }

    private Kind kind(CleanupItem item) {
        if (item.removesRestorePoint()) {
            return Kind.NONE;
        }
        if (!item.removeZip() && CleanupPlanner.keepsIntactZip(snapshot, record(item.backupId()))) {
            return Kind.ZIP;
        }
        boolean localGitStays = !item.removeGit() && snapshot.localGitSnapshots().containsKey(item.backupId());
        return localGitStays ? Kind.LOCAL_GIT : Kind.REMOTE;
    }

    boolean mayDownload(List<CleanupItem> items) {
        return items.stream().anyMatch(item -> kind(item) == Kind.REMOTE);
    }

    void proveSafetyFloor() throws IOException, InterruptedException {
        BackupRecord record = snapshot.record(safetyFloor).orElseThrow(RemainingCopies::unverifiedFloor);
        boolean proven = verified(record, DestinationType.ZIP) && zipProblem(record).isEmpty()
                || verified(record, DestinationType.GIT) && localGitProblem(record.manifest()).isEmpty();
        if (!proven) {
            throw unverifiedFloor();
        }
    }

    /** Leaves out, with the reason, each item whose remaining copy cannot be proven. */
    List<CleanupItem> prove(List<CleanupItem> items, Map<BackupId, String> failures) throws InterruptedException {
        Map<BackupId, String> problems = new LinkedHashMap<>();
        List<BackupManifest> onlyOnRemote = new ArrayList<>();
        for (CleanupItem item : items) {
            BackupId backupId = item.backupId();
            BackupRecord record = record(backupId);
            Kind kind = kind(item);
            if (kind == Kind.REMOTE) {
                onlyOnRemote.add(record.manifest());
                continue;
            }
            Optional<String> problem = switch (kind) {
                case ZIP -> zipProblem(record);
                case LOCAL_GIT -> localGitProblem(record.manifest());
                default -> Optional.empty();
            };
            problem.ifPresent(reason -> problems.put(backupId, reason));
            if (item.removeGit() && Snapshot.synchronizedRemoteCopy(record)) {
                // The backup stays listed as synced, so the remote must still have it.
                remoteCommits.put(backupId, snapshot.localGitSnapshots().get(backupId).commitId());
            }
        }
        if (!onlyOnRemote.isEmpty()) {
            problems.putAll(remoteProblems(onlyOnRemote));
        }
        return without(problems, items, failures);
    }

    /** Leaves out, with the reason, each item that relies on a copy that is no longer the one that was proven. */
    List<CleanupItem> confirm(List<CleanupItem> items, Map<BackupId, String> failures) throws Exception {
        Map<BackupId, String> problems = new LinkedHashMap<>();
        remoteCommits.keySet().retainAll(items.stream().map(CleanupItem::backupId).toList());
        // The remote is asked first, because its answer takes the longest.
        if (!remoteCommits.isEmpty()) {
            try {
                compare(remoteCommits, AsyncTasks.await(git.restorableRemoteCommits(worldId)), GONE, problems);
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception unreachable) {
                String reason = UNCONFIRMED + SafeText.from(unreachable, NO_ANSWER, REASON_LENGTH);
                remoteCommits.keySet().forEach(backupId -> problems.put(backupId, reason));
            }
        }
        Map<BackupId, String> changedHere = new LinkedHashMap<>();
        if (!localCommits.isEmpty()) {
            compare(localCommits, AsyncTasks.await(git.listSnapshots(Optional.of(worldId))).stream()
                    .collect(Collectors.toMap(GitSnapshot::backupId, GitSnapshot::commitId)),
                    "The local Git copy" + CHANGED, changedHere);
        }
        zips.entrySet().stream().filter(proven -> !proven.getValue().unchanged())
                .forEach(proven -> changedHere.put(proven.getKey(), "The ZIP copy" + CHANGED));
        if (changedHere.containsKey(safetyFloor)) {
            throw unverifiedFloor();
        }
        problems.putAll(changedHere);
        return without(problems, items, failures);
    }

    private static void compare(Map<BackupId, String> proven, Map<BackupId, String> now, String reason,
            Map<BackupId, String> problems) {
        proven.entrySet().stream().filter(copy -> !copy.getValue().equals(now.get(copy.getKey())))
                .forEach(copy -> problems.put(copy.getKey(), reason));
    }

    private static List<CleanupItem> without(
            Map<BackupId, String> problems, List<CleanupItem> items, Map<BackupId, String> failures) {
        failures.putAll(problems);
        return items.stream().filter(item -> !problems.containsKey(item.backupId())).toList();
    }

    // A restore opens the archive that the backup list names, and refuses one with another manifest.
    private Optional<String> zipProblem(BackupRecord record) {
        BackupId backupId = record.manifest().backupId();
        if (zips.containsKey(backupId)) {
            return Optional.empty();
        }
        try {
            Path archive = snapshot.zipStore().root().resolve(record.result().destination(DestinationType.ZIP)
                    .flatMap(DestinationResult::artifactId).orElseThrow());
            // Taken before the archive is read, so a change during the read counts as one.
            ZipState state = ZipState.of(archive);
            ZipVerification zip = snapshot.zipStore().verify(archive);
            if (zip.valid() && zip.manifest().equals(Optional.of(record.manifest()))) {
                zips.put(backupId, state);
                return Optional.empty();
            }
        } catch (IOException unreadable) {
            // The same answer as for a damaged archive.
        }
        return Optional.of("The ZIP copy of this backup is damaged, was renamed or cannot be read, so its local Git"
                + " copy was not deleted. Verify this backup, then review cleanup again.");
    }

    private Optional<String> localGitProblem(BackupManifest manifest) throws InterruptedException {
        BackupId backupId = manifest.backupId();
        String reason;
        try {
            GitVerification local = AsyncTasks.await(git.verifyCurrentSnapshot(worldId, backupId));
            GitSnapshot listed = snapshot.localGitSnapshots().get(backupId);
            if (listed != null && local.valid() && local.manifest().equals(Optional.of(manifest))) {
                localCommits.put(backupId, listed.commitId());
                return Optional.empty();
            }
            reason = local.valid() ? "It holds a different backup than the backup list says." : local.message();
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            reason = SafeText.from(failure, "Git failed", REASON_LENGTH);
        }
        return Optional.of("The local Git copy of this backup could not be verified, so its ZIP was not deleted. " + reason);
    }

    private Map<BackupId, String> remoteProblems(List<BackupManifest> backups) throws InterruptedException {
        GitRemoteProofResult result = new GitRemoteProofResult(Map.of(), Map.of());
        String reason = NO_ANSWER;
        try {
            result = AsyncTasks.await(git.proveRemoteCopies(worldId, backups));
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            reason = SafeText.from(failure, NO_ANSWER, REASON_LENGTH);
        }
        remoteCommits.putAll(result.commits());
        Map<BackupId, String> problems = new LinkedHashMap<>();
        for (BackupManifest backup : backups) {
            if (!result.commits().containsKey(backup.backupId())) {
                problems.put(backup.backupId(), UNCONFIRMED
                        + SafeText.of(result.problems().getOrDefault(backup.backupId(), reason), NO_ANSWER, REASON_LENGTH));
            }
        }
        return problems;
    }

    private BackupRecord record(BackupId backupId) {
        return snapshot.record(backupId).orElseThrow();
    }

    private static boolean verified(BackupRecord record, DestinationType type) {
        return record.result().destination(type)
                .filter(destination -> destination.verificationStatus() == VerificationStatus.VERIFIED)
                .isPresent();
    }

    private static IOException unverifiedFloor() {
        return new IOException("The newest verified backup could not be verified again, so nothing was deleted."
                + " Verify it, then review cleanup again.");
    }
}
