package dev.ishaanko.worldarchive.model;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** The status is derived and never trusted from disk, so a change of rules cannot invalidate an old record. */
public record BackupResult(
        BackupId backupId,
        WorldId worldId,
        List<DestinationResult> destinations,
        Instant completedAt) {
    public BackupResult {
        destinations = List.copyOf(destinations);
        if (destinations.stream().map(DestinationResult::destination).distinct().count() != destinations.size()) {
            throw new IllegalArgumentException("Each destination may appear at most once");
        }
    }

    public BackupStatus status() {
        boolean succeeded = any(DestinationStatus.SUCCESS);
        boolean failed = any(DestinationStatus.FAILED);
        if (any(DestinationStatus.PENDING_SYNC) || succeeded && failed) {
            return BackupStatus.PARTIAL_SUCCESS;
        }
        if (succeeded) {
            return BackupStatus.SUCCESS;
        }
        return failed ? BackupStatus.FAILED : BackupStatus.SKIPPED;
    }

    public Optional<DestinationResult> destination(DestinationType type) {
        return destinations.stream().filter(result -> result.destination() == type).findFirst();
    }

    public boolean hasCopy() {
        return destinations.stream().anyMatch(DestinationResult::isDurable);
    }

    private boolean any(DestinationStatus status) {
        return destinations.stream().anyMatch(result -> result.status() == status);
    }
}
