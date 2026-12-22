package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupId;
import java.time.Instant;
import java.util.List;

public record GitConversion(
        List<BackupId> converted,
        int unchanged,
        List<Failure> failures,
        long bytesFreed,
        boolean cancelled) {
    public GitConversion {
        converted = List.copyOf(converted);
        failures = List.copyOf(failures);
    }

    public record Failure(BackupId backupId, Instant createdAt, String reason) {
    }
}
