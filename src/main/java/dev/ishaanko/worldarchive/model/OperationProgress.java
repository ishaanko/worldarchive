package dev.ishaanko.worldarchive.model;

import java.util.Optional;
import java.util.OptionalDouble;

/** A zero total means that the total is not yet known. */
public record OperationProgress(
        OperationId operationId,
        WorldId worldId,
        Optional<BackupId> backupId,
        BackupOperation operation,
        OperationPhase phase,
        long completedUnits,
        long totalUnits,
        String message) {
    private static final int MAXIMUM_MESSAGE_LENGTH = 512;

    public OperationProgress {
        if (completedUnits < 0 || totalUnits < 0) {
            throw new IllegalArgumentException("Progress units must not be negative");
        }
        if (totalUnits > 0 && completedUnits > totalUnits) {
            throw new IllegalArgumentException("Completed units must not exceed the known total");
        }
        if (message.length() > MAXIMUM_MESSAGE_LENGTH || message.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Progress message is too long or contains control characters");
        }
    }

    public OptionalDouble fraction() {
        return totalUnits == 0 ? OptionalDouble.empty() : OptionalDouble.of((double) completedUnits / totalUnits);
    }
}
