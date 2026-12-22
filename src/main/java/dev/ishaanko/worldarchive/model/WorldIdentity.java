package dev.ishaanko.worldarchive.model;

import java.util.Optional;

public record WorldIdentity(WorldId worldId, Optional<BackupId> sourceBackupId) {
    public static final int CURRENT_SCHEMA_VERSION = 1;

    public static WorldIdentity original(WorldId worldId) {
        return new WorldIdentity(worldId, Optional.empty());
    }

    public static WorldIdentity restoredCopy(WorldId worldId, BackupId sourceBackupId) {
        return new WorldIdentity(worldId, Optional.of(sourceBackupId));
    }
}
