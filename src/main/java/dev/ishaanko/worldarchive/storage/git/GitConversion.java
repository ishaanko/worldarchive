package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupId;
import java.time.Instant;
import java.util.List;
import java.util.OptionalLong;

/** @param bytesFreed empty when no space is known to be free now, for example because it could not be measured */
public record GitConversion(
        List<BackupId> converted,
        int unchanged,
        List<Failure> failures,
        OptionalLong bytesFreed,
        boolean cancelled) {
    public GitConversion {
        converted = List.copyOf(converted);
        failures = List.copyOf(failures);
    }

    public record Failure(BackupId backupId, Instant createdAt, String reason) {
    }
}
