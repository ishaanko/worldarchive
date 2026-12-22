package dev.ishaanko.worldarchive.config;

import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Path;
import java.util.Optional;

public record WorldConfig(
        WorldId worldId,
        boolean enabled,
        Path path,
        Optional<String> remoteUrl,
        Optional<Path> zipDestination,
        StoragePolicy storagePolicy) {
    public WorldConfig {
        path = path.toAbsolutePath().normalize();
        remoteUrl = remoteUrl.map(RemoteUrlPolicy::validateConfiguredPlain);
        zipDestination = zipDestination.map(destination -> destination.toAbsolutePath().normalize());
    }

    public static WorldConfig defaults(WorldId worldId, Path path) {
        return new WorldConfig(worldId, true, path, Optional.empty(), Optional.empty(), StoragePolicy.defaults());
    }

    public WorldConfig withEnabled(boolean enabled) {
        return new WorldConfig(worldId, enabled, path, remoteUrl, zipDestination, storagePolicy);
    }

    public WorldConfig withPath(Path path) {
        return new WorldConfig(worldId, enabled, path, remoteUrl, zipDestination, storagePolicy);
    }

    public WorldConfig withRemoteUrl(Optional<String> remoteUrl) {
        return new WorldConfig(worldId, enabled, path, remoteUrl, zipDestination, storagePolicy);
    }

    public WorldConfig withZipDestination(Optional<Path> zipDestination) {
        return new WorldConfig(worldId, enabled, path, remoteUrl, zipDestination, storagePolicy);
    }

    public WorldConfig withStoragePolicy(StoragePolicy storagePolicy) {
        return new WorldConfig(worldId, enabled, path, remoteUrl, zipDestination, storagePolicy);
    }
}
