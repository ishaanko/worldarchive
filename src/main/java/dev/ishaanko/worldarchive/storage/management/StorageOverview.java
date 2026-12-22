package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.config.StoragePolicy;

public record StorageOverview(
        StoragePolicy policy,
        long gitBytes,
        long zipBytes,
        boolean unmeteredStoragePresent,
        StorageForecast forecast,
        boolean cleanupReviewRecommended) {
    public long totalBytes() {
        return Math.addExact(gitBytes, zipBytes);
    }
}
