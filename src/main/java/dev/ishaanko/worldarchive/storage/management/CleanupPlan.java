package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.OperationId;
import dev.ishaanko.worldarchive.model.WorldId;
import java.time.Instant;
import java.util.List;
import java.util.Set;

public record CleanupPlan(
        OperationId confirmationToken,
        WorldId worldId,
        Instant expiresAt,
        long currentBytes,
        long targetBytes,
        List<CleanupItem> items,
        Set<BackupId> protectedBackups,
        BackupId verifiedSafetyFloor,
        boolean targetReachable,
        String fingerprint) {
    public CleanupPlan {
        items = List.copyOf(items);
        protectedBackups = Set.copyOf(protectedBackups);
        if (!protectedBackups.contains(verifiedSafetyFloor)) {
            throw new IllegalArgumentException("Verified safety floor must be protected");
        }
    }
}
