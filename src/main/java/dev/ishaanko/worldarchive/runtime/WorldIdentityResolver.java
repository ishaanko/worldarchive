package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.config.WorldIdentityStore;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.settings.WorldFolderDiscovery;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.BackupWorldSelection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Finds the identity of a world and keeps one folder per identity. A world is keyed by its real folder, so a link or
 * junction to the saves or world folder is followed. {@link #resolve} reads the disk, so call it from a worker; the
 * checks the render thread makes read memory only.
 */
public final class WorldIdentityResolver {
    private static final int MESSAGE_LIMIT = 300;

    private final Path savesDirectory;

    private final WorldIdentityStore identities;

    private final Listener listener;

    // Guarded by this; the two maps are kept in step.
    private final Map<WorldId, Path> pathsByWorld = new HashMap<>();

    private final Map<Path, WorldId> worldsByPath = new HashMap<>();

    private Map<WorldId, Path> configured = Map.of();

    private WorldArchiveConfig settings;

    // Changes with the settings and every claim, so a storage check knows when it is out of date.
    private long version;

    private Optional<String> storageIssue = Optional.empty();

    public WorldIdentityResolver(Path savesDirectory, WorldIdentityStore identities, Listener listener) {
        this.savesDirectory = savesDirectory.toAbsolutePath().normalize();
        this.identities = identities;
        this.listener = listener;
    }

    public interface Listener {
        void found(WorldId worldId, Path worldDirectory);

        /** A settings scan then gives the copy its own identity. */
        void copyFound(Path copy);
    }

    public sealed interface Resolution {
        record Resolved(BackupWorldContext world) implements Resolution {
        }

        /** Asking again gives the same answer until the settings change. */
        record Refused(String reason) implements Resolution {
        }
    }

    public boolean inSaves(BackupWorldSelection selection) {
        return WorldFolderDiscovery.isDirectChild(savesDirectory, selection.worldDirectory());
    }

    /** Creates an identity for a world that has none. */
    public Resolution resolve(BackupWorldSelection selection) throws IOException {
        if (!inSaves(selection)) {
            return new Resolution.Refused("WorldArchive backs up only the worlds in the saves folder.");
        }
        Optional<Path> world = WorldFolderDiscovery.realWorld(selection.worldDirectory());
        if (world.isEmpty()) {
            return new Resolution.Refused("This folder has no level.dat, so it is not a world WorldArchive can back up.");
        }
        WorldId worldId = identities.loadOrCreate(world.get());
        if (!register(worldId, world.get())) {
            listener.copyFound(world.get());
            return new Resolution.Refused("This world is a copy of another world. WorldArchive gives the copy its"
                    + " own backups in a moment; try again then.");
        }
        return new Resolution.Resolved(new BackupWorldContext(
                worldId, world.get(), selection.worldsDirectory(), selection.storageName(), selection.displayName()));
    }

    /**
     * Refused while another folder still carries the identity: this folder is then a copy. A claim whose folder is
     * gone, or carries another identity now, is stale.
     */
    public boolean register(WorldId worldId, Path worldDirectory) {
        Path world = worldDirectory.toAbsolutePath().normalize();
        boolean unlisted;
        boolean moved;
        synchronized (this) {
            Path claimed = pathsByWorld.get(worldId);
            if (claimed != null && !claimed.equals(world) && carries(claimed, worldId)) {
                return false;
            }
            long before = version;
            claim(worldId, world);
            moved = version != before;
            unlisted = !world.equals(configured.get(worldId));
        }
        if (moved) {
            checkStorage();
        }
        if (unlisted) {
            listener.found(worldId, world);
        }
        return true;
    }

    /** The settings win over every earlier claim. */
    public void configure(WorldArchiveConfig config) {
        synchronized (this) {
            settings = config;
            configured = config.worlds().stream().collect(Collectors.toUnmodifiableMap(
                    WorldConfig::worldId, world -> world.path().toAbsolutePath().normalize()));
            configured.forEach(this::claim);
            version++;
        }
        checkStorage();
    }

    public synchronized boolean isRegistered(WorldId worldId, Path worldDirectory) {
        Path world = worldDirectory.toAbsolutePath().normalize();
        return world.equals(pathsByWorld.get(worldId)) && worldId.equals(worldsByPath.get(world));
    }

    /** Why backups are paused: a backup folder is inside a known world. */
    public synchronized Optional<String> storageIssue() {
        return storageIssue;
    }

    private void checkStorage() {
        WorldArchiveConfig checked;
        List<Path> worlds;
        long checkedAt;
        synchronized (this) {
            if (settings == null) {
                return;
            }
            checked = settings;
            worlds = List.copyOf(worldsByPath.keySet());
            checkedAt = version;
        }
        Optional<String> issue;
        try {
            checked.validateDestinations(worlds);
            issue = Optional.empty();
        } catch (IOException failure) {
            issue = Optional.of("Backups are paused: " + SafeText.from(failure, "a backup folder is inside a world",
                    MESSAGE_LIMIT) + ". Choose another backup folder in WorldArchive settings.");
        }
        synchronized (this) {
            if (version == checkedAt) {
                storageIssue = issue;
            }
        }
    }

    private void claim(WorldId worldId, Path world) {
        Path previousPath = pathsByWorld.put(worldId, world);
        if (previousPath != null && !previousPath.equals(world)) {
            worldsByPath.remove(previousPath, worldId);
        }
        WorldId previousWorld = worldsByPath.put(world, worldId);
        if (previousWorld != null && !previousWorld.equals(worldId)) {
            pathsByWorld.remove(previousWorld, world);
        }
        if (!world.equals(previousPath)) {
            version++;
        }
    }

    // A folder that cannot be read still counts as carrying the identity.
    private boolean carries(Path folder, WorldId worldId) {
        if (!Files.isDirectory(folder)) {
            return false;
        }
        try {
            return identities.loadExisting(folder)
                    .map(identity -> identity.worldId().equals(worldId))
                    .orElse(false);
        } catch (IOException exception) {
            return true;
        }
    }
}
