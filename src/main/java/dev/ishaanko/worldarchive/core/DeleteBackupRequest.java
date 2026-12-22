package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.WorldId;
import java.util.List;

/**
 * A delete the player confirmed. It goes ahead only while the backup list still names exactly {@code copies},
 * checked inside the world's gate.
 */
public record DeleteBackupRequest(WorldId worldId, BackupId backupId, List<DestinationResult> copies) {
    public DeleteBackupRequest {
        copies = List.copyOf(copies);
        if (copies.stream().noneMatch(DestinationResult::isDurable)) {
            throw new IllegalArgumentException("A delete must name at least one copy of the backup");
        }
    }
}
