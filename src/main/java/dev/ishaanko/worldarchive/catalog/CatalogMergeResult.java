package dev.ishaanko.worldarchive.catalog;

import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/** A merge only adds a missing backup or a missing copy; a discovered record that disagrees is a conflict. */
public record CatalogMergeResult(CatalogMergeStatus status, BackupRecord record) {
    public static CatalogMergeResult merge(Optional<BackupRecord> existing, BackupRecord discovered) {
        if (existing.isEmpty()) {
            return new CatalogMergeResult(CatalogMergeStatus.ADDED, discovered);
        }
        BackupRecord current = existing.get();
        if (!current.manifest().equals(discovered.manifest())) {
            return new CatalogMergeResult(CatalogMergeStatus.CONFLICT, current);
        }
        Map<DestinationType, DestinationResult> destinations = new EnumMap<>(DestinationType.class);
        current.result().destinations().forEach(copy -> destinations.put(copy.destination(), copy));
        boolean added = false;
        for (DestinationResult candidate : discovered.result().destinations()) {
            DestinationResult known = destinations.putIfAbsent(candidate.destination(), candidate);
            if (known == null) {
                added = true;
            } else if (!sameArtifact(known, candidate)) {
                return new CatalogMergeResult(CatalogMergeStatus.CONFLICT, current);
            }
        }
        if (!added) {
            return new CatalogMergeResult(CatalogMergeStatus.UNCHANGED, current);
        }
        Instant listed = current.result().completedAt();
        Instant found = discovered.result().completedAt();
        BackupRecord merged = current.withDestinations(destinations.values(), listed.isAfter(found) ? listed : found);
        return new CatalogMergeResult(CatalogMergeStatus.MERGED, merged);
    }

    private static boolean sameArtifact(DestinationResult known, DestinationResult candidate) {
        return known.artifactId().equals(candidate.artifactId())
                && known.ownership() == candidate.ownership()
                && known.importSourceId().equals(candidate.importSourceId());
    }
}
