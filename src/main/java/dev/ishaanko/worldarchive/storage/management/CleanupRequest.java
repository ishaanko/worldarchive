package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.OperationId;
import java.util.Set;

public record CleanupRequest(OperationId confirmationToken, Set<BackupId> selectedBackups) {
    public CleanupRequest {
        selectedBackups = Set.copyOf(selectedBackups);
        if (selectedBackups.isEmpty()) {
            throw new IllegalArgumentException("Cleanup selection must not be empty");
        }
    }
}
