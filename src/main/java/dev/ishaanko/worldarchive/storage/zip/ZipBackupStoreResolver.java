package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.model.WorldId;

@FunctionalInterface
public interface ZipBackupStoreResolver {
    ZipBackupStore store(WorldId worldId);

    default ZipBackupStore defaultStore() {
        throw new IllegalStateException("No default ZIP store is available");
    }
}
