package dev.ishaanko.worldarchive.catalog;

import dev.ishaanko.worldarchive.model.ArtifactOwnership;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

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

    /** In WorldArchive's own folders the ID alone names the copy, whether it was made there or imported. */
    private static boolean sameArtifact(DestinationResult known, DestinationResult candidate) {
        boolean bothOwn = known.ownership() != ArtifactOwnership.EXTERNAL
                && candidate.ownership() != ArtifactOwnership.EXTERNAL;
        return known.artifactId().equals(candidate.artifactId())
                && (bothOwn || known.importSourceId().equals(candidate.importSourceId()));
    }
}
