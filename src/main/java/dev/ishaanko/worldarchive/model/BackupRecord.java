package dev.ishaanko.worldarchive.model;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public record BackupRecord(BackupManifest manifest, BackupResult result) {
    public BackupRecord {
        if (!manifest.backupId().equals(result.backupId())) {
            throw new IllegalArgumentException("Manifest and result backup IDs differ");
        }
        if (!manifest.worldId().equals(result.worldId())) {
            throw new IllegalArgumentException("Manifest and result world IDs differ");
        }
        if (result.completedAt().isBefore(manifest.createdAt())) {
            throw new IllegalArgumentException("Backup cannot complete before it was created");
        }
    }

    public BackupRecord withDestinations(Collection<DestinationResult> destinations) {
        return withDestinations(destinations, result.completedAt());
    }

    public BackupRecord withDestinations(Collection<DestinationResult> destinations, Instant completedAt) {
        return new BackupRecord(manifest, new BackupResult(
                manifest.backupId(), manifest.worldId(), List.copyOf(destinations), completedAt));
    }
}
