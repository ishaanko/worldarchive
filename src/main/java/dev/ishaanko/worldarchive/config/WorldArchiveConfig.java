package dev.ishaanko.worldarchive.config;

import dev.ishaanko.worldarchive.model.WorldId;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

public record WorldArchiveConfig(
        TriggerConfig triggers,
        GitDestinationConfig git,
        ZipDestinationConfig zip,
        List<WorldConfig> worlds) {
    public static final int CURRENT_SCHEMA_VERSION = 7;

    public WorldArchiveConfig {
        worlds = List.copyOf(worlds);
        Set<WorldId> worldIds = new HashSet<>();
        Set<Path> worldPaths = new HashSet<>();
        for (WorldConfig world : worlds) {
            if (!worldIds.add(world.worldId())) {
                throw new IllegalArgumentException("Duplicate per-world configuration: " + world.worldId());
            }
            if (!worldPaths.add(world.path())) {
                throw new IllegalArgumentException("Multiple world IDs use the same path: " + world.path());
            }
        }
    }

    public static WorldArchiveConfig defaults() {
        return new WorldArchiveConfig(
                TriggerConfig.defaults(),
                GitDestinationConfig.defaults(),
                ZipDestinationConfig.defaults(),
                List.of());
    }

    public WorldArchiveConfig withGit(GitDestinationConfig git) {
        return new WorldArchiveConfig(triggers, git, zip, worlds);
    }

    public WorldArchiveConfig withZip(ZipDestinationConfig zip) {
        return new WorldArchiveConfig(triggers, git, zip, worlds);
    }

    public WorldArchiveConfig withWorlds(List<WorldConfig> worlds) {
        return new WorldArchiveConfig(triggers, git, zip, worlds);
    }

    public WorldArchiveConfig withWorld(WorldId worldId, UnaryOperator<WorldConfig> update) {
        if (world(worldId).isEmpty()) {
            throw new IllegalArgumentException("No settings exist for world " + worldId);
        }
        return withWorlds(worlds.stream()
                .map(world -> world.worldId().equals(worldId) ? update.apply(world) : world)
                .toList());
    }

    public Optional<WorldConfig> world(WorldId worldId) {
        return worlds.stream().filter(world -> world.worldId().equals(worldId)).findFirst();
    }

    public WorldArchiveConfig canonicalize() throws IOException {
        List<WorldConfig> canonicalWorlds = new ArrayList<>(worlds.size());
        for (WorldConfig world : worlds) {
            canonicalWorlds.add(world
                    .withPath(PathSafety.canonicalize(world.path()))
                    .withZipDestination(canonical(world.zipDestination())));
        }
        return new WorldArchiveConfig(
                triggers,
                git.withRepository(canonical(git.repository())),
                zip.withDestination(canonical(zip.destination())),
                canonicalWorlds);
    }

    // Switched-off destinations are checked too, so switching one on can never write into a world.
    public WorldArchiveConfig validateDestinations(Collection<Path> knownWorldPaths) throws IOException {
        WorldArchiveConfig canonical = canonicalize();
        Set<Path> sourceWorlds = new LinkedHashSet<>(PathSafety.canonicalizeAll(knownWorldPaths));
        canonical.worlds().forEach(world -> sourceWorlds.add(world.path()));
        for (Path destination : canonical.destinations()) {
            PathSafety.requireOutsideWorlds(destination, sourceWorlds);
        }
        return canonical;
    }

    public List<Path> destinations() {
        List<Path> destinations = new ArrayList<>(worlds.size() + 2);
        git.repository().ifPresent(destinations::add);
        zip.destination().ifPresent(destinations::add);
        worlds.forEach(world -> world.zipDestination().ifPresent(destinations::add));
        return destinations;
    }

    private static Optional<Path> canonical(Optional<Path> path) throws IOException {
        return path.isEmpty() ? path : Optional.of(PathSafety.canonicalize(path.get()));
    }
}
