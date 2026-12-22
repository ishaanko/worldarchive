package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.model.BackupId;
import java.util.Map;
import java.util.Optional;

public record CleanupResult(
        long bytesBefore,
        long bytesAfter,
        Map<BackupId, String> failures,
        Optional<String> warning) {
    public CleanupResult {
        failures = Map.copyOf(failures);
    }

    public long reclaimedBytes() {
        return Math.max(0, bytesBefore - bytesAfter);
    }
}
