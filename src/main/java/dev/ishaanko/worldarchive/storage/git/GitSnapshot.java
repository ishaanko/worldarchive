package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.WorldId;
import java.time.Instant;

/** One backup's snapshot: the ref that names it, the commit it points at, and that commit's time. */
public record GitSnapshot(WorldId worldId, BackupId backupId, String refName, String commitId, Instant committedAt) {
    public GitSnapshot {
        if (!refName.equals(refName(worldId, backupId))) {
            throw new IllegalArgumentException("Snapshot ref does not match its identities");
        }
        if (!GitRepository.isObjectId(commitId)) {
            throw new IllegalArgumentException("Snapshot commit is not a SHA-1 object ID");
        }
    }

    public static String refName(WorldId worldId, BackupId backupId) {
        return "refs/heads/worldarchive/" + worldId + "/" + backupId;
    }
}
