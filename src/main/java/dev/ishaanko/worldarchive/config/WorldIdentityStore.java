package dev.ishaanko.worldarchive.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.model.WorldIdentity;
import dev.ishaanko.worldarchive.support.AtomicFiles;
import dev.ishaanko.worldarchive.support.JsonFields;
import dev.ishaanko.worldarchive.support.LockedFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;

// The identity in <world>/.worldarchive/world.json keeps a world's backups its own when the folder moves.
public final class WorldIdentityStore {
    private static final String METADATA_DIRECTORY = ".worldarchive";
    private static final String IDENTITY_FILE = "world.json";
    private static final int MAXIMUM_IDENTITY_BYTES = 4_096;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final JsonFields<IOException> FIELDS = new JsonFields<>(IOException::new);

    public WorldId loadOrCreate(Path worldDirectory) throws IOException {
        return loadOrCreateIdentity(worldDirectory).worldId();
    }

    public WorldIdentity loadOrCreateIdentity(Path worldDirectory) throws IOException {
        Path identityFile = prepareIdentityFile(worldDirectory);
        return new LockedFile(identityFile).withLock(() -> {
            if (Files.exists(identityFile, LinkOption.NOFOLLOW_LINKS)) {
                return read(identityFile);
            }
            return write(identityFile, WorldIdentity.original(WorldId.create()));
        });
    }

    public Optional<WorldIdentity> loadExisting(Path worldDirectory) throws IOException {
        Path identityFile = identityFile(worldDirectory.toRealPath());
        return Files.exists(identityFile, LinkOption.NOFOLLOW_LINKS)
                ? Optional.of(read(identityFile))
                : Optional.empty();
    }

    public WorldIdentity createFreshRestoredCopyIdentity(Path restoredWorldDirectory, BackupId sourceBackupId)
            throws IOException {
        Path identityFile = prepareIdentityFile(restoredWorldDirectory);
        return new LockedFile(identityFile).withLock(() ->
                write(identityFile, WorldIdentity.restoredCopy(WorldId.create(), sourceBackupId)));
    }

    // For a folder copied in a file manager; nothing changes when it no longer carries copiedId.
    public WorldIdentity giveCopyItsOwnIdentity(Path copyDirectory, WorldId copiedId) throws IOException {
        Path identityFile = prepareIdentityFile(copyDirectory);
        return new LockedFile(identityFile).withLock(() -> {
            WorldIdentity current = read(identityFile);
            return current.worldId().equals(copiedId)
                    ? write(identityFile, WorldIdentity.original(WorldId.create()))
                    : current;
        });
    }

    private static Path identityFile(Path realWorld) throws IOException {
        if (!Files.isDirectory(realWorld, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("World path is not a directory: " + realWorld);
        }
        Path metadata = realWorld.resolve(METADATA_DIRECTORY);
        if (Files.isSymbolicLink(metadata)) {
            throw new IOException("World identity metadata directory must not be a symbolic link");
        }
        return metadata.resolve(IDENTITY_FILE);
    }

    private static Path prepareIdentityFile(Path worldDirectory) throws IOException {
        Path world = worldDirectory.toRealPath();
        Path metadata = identityFile(world).getParent();
        Files.createDirectories(metadata);
        Path realMetadata = metadata.toRealPath();
        if (!realMetadata.startsWith(world)) {
            throw new IOException("World identity metadata escaped the world directory");
        }
        return realMetadata.resolve(IDENTITY_FILE);
    }

    private static WorldIdentity read(Path identityFile) throws IOException {
        JsonObject object = FIELDS.parseObject(
                AtomicFiles.readUtf8(identityFile, MAXIMUM_IDENTITY_BYTES), "World identity");
        int schemaVersion = FIELDS.requiredInt(object, "schemaVersion");
        if (schemaVersion != WorldIdentity.CURRENT_SCHEMA_VERSION) {
            throw new IOException("Unsupported world identity schema: " + schemaVersion);
        }
        try {
            WorldId worldId = WorldId.parse(FIELDS.requiredString(object, "worldId"));
            Optional<BackupId> sourceBackupId = FIELDS.optionalString(object, "sourceBackupId").map(BackupId::parse);
            return new WorldIdentity(worldId, sourceBackupId);
        } catch (IllegalArgumentException exception) {
            throw new IOException("World identity is malformed or invalid", exception);
        }
    }

    private static WorldIdentity write(Path identityFile, WorldIdentity identity) throws IOException {
        JsonObject object = new JsonObject();
        object.addProperty("schemaVersion", WorldIdentity.CURRENT_SCHEMA_VERSION);
        object.addProperty("worldId", identity.worldId().toString());
        identity.sourceBackupId().ifPresent(id -> object.addProperty("sourceBackupId", id.toString()));
        AtomicFiles.writeUtf8(identityFile, GSON.toJson(object) + "\n", MAXIMUM_IDENTITY_BYTES);
        return identity;
    }
}
