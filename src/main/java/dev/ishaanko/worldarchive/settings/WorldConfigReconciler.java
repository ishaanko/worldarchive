package dev.ishaanko.worldarchive.settings;

import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

// Matches the world folders on disk to stored settings by the identity each carries, not by folder name.
public final class WorldConfigReconciler {
    private WorldConfigReconciler() {
    }

    // Each copy needs its own identity before reconcile, so it never takes over the original's history.
    public static List<Copy> copies(List<WorldConfig> stored, List<DiscoveredWorld> found) {
        Map<WorldId, WorldConfig> storedById = byId(stored);
        List<Copy> copies = new ArrayList<>();
        for (var group : groupById(found).entrySet()) {
            WorldConfig known = storedById.get(group.getKey());
            List<Path> folders = group.getValue();
            if (folders.size() > 1 && known != null && folders.contains(known.path())) {
                folders.stream()
                        .filter(folder -> !folder.equals(known.path()))
                        .forEach(folder -> copies.add(new Copy(folder, group.getKey(), known.path())));
            }
        }
        return List.copyOf(copies);
    }

    public static Reconciliation reconcile(List<WorldConfig> stored, List<DiscoveredWorld> found) {
        Map<WorldId, WorldConfig> storedById = byId(stored);
        Set<Path> storedPaths = stored.stream().map(WorldConfig::path).collect(Collectors.toSet());
        List<WorldConfig> worlds = new ArrayList<>();
        List<WorldNotice> notices = new ArrayList<>();
        for (var group : groupById(found).entrySet()) {
            WorldConfig known = storedById.get(group.getKey());
            Optional<Path> owner = owner(group.getValue(), known);
            if (owner.isEmpty()) {
                notices.add(new WorldNotice.SharedIdentity(group.getValue()));
            } else if (known != null) {
                worlds.add(known.withPath(owner.get()));
            } else {
                worlds.add(WorldConfig.defaults(group.getKey(), owner.get()));
                if (storedPaths.contains(owner.get())) {
                    notices.add(new WorldNotice.IdentityReplaced(owner.get()));
                }
            }
        }
        keepUnmatched(stored, worlds);
        return new Reconciliation(worlds, notices);
    }

    private static Optional<Path> owner(List<Path> folders, WorldConfig known) {
        if (folders.size() == 1) {
            return Optional.of(folders.getFirst());
        }
        return known != null && folders.contains(known.path()) ? Optional.of(known.path()) : Optional.empty();
    }

    // A world's settings lead to its backups, so they outlive its folder even when another world takes that folder.
    private static void keepUnmatched(List<WorldConfig> stored, List<WorldConfig> worlds) {
        Set<WorldId> usedIds = new HashSet<>();
        Set<Path> usedPaths = new HashSet<>();
        worlds.forEach(world -> {
            usedIds.add(world.worldId());
            usedPaths.add(world.path());
        });
        for (WorldConfig world : stored) {
            if (!usedIds.contains(world.worldId())) {
                worlds.add(usedPaths.contains(world.path()) ? world.withPath(missingFolder(world)) : world);
            }
        }
    }

    // Settings hold one world per path. This one never exists, and its last name is the one the screens show.
    private static Path missingFolder(WorldConfig world) {
        Path folder = world.path();
        return folder.resolveSibling(".worldarchive-missing-" + world.worldId()).resolve(folder.getFileName());
    }

    private static Map<WorldId, WorldConfig> byId(List<WorldConfig> stored) {
        return stored.stream().collect(Collectors.toMap(WorldConfig::worldId, Function.identity()));
    }

    private static Map<WorldId, List<Path>> groupById(List<DiscoveredWorld> found) {
        Map<WorldId, List<Path>> groups = new LinkedHashMap<>();
        for (DiscoveredWorld world : found) {
            groups.computeIfAbsent(world.worldId(), _ -> new ArrayList<>()).add(world.path());
        }
        return groups;
    }

    public record DiscoveredWorld(Path path, WorldId worldId) {
        public DiscoveredWorld {
            path = path.toAbsolutePath().normalize();
        }
    }

    public record Reconciliation(List<WorldConfig> worlds, List<WorldNotice> notices) {
    }

    public record Copy(Path folder, WorldId copiedId, Path original) {
    }
}
