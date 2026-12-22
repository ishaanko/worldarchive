package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;

public record RuntimeStoragePaths(
        Path gitRepository,
        Path zipDirectory,
        Map<WorldId, Path> worldZipDirectories) {
    public RuntimeStoragePaths {
        gitRepository = normalize(gitRepository);
        zipDirectory = normalize(zipDirectory);
        worldZipDirectories = Map.copyOf(worldZipDirectories);
    }

    /** The settings must have their default folders filled in already. */
    static RuntimeStoragePaths from(WorldArchiveConfig config) {
        return new RuntimeStoragePaths(
                config.git().repository().orElseThrow(),
                config.zip().destination().orElseThrow(),
                config.worlds().stream()
                        .filter(world -> world.zipDestination().isPresent())
                        .collect(Collectors.toUnmodifiableMap(
                                WorldConfig::worldId,
                                world -> normalize(world.zipDestination().orElseThrow()))));
    }

    public Path zipDirectory(WorldId worldId) {
        return worldZipDirectories.getOrDefault(worldId, zipDirectory);
    }

    private static Path normalize(Path path) {
        return path.toAbsolutePath().normalize();
    }
}
