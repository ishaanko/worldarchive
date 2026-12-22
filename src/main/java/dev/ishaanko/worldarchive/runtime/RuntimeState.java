package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.SerializedBackupCoordinator;
import dev.ishaanko.worldarchive.importing.FileBackupImportService;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.recovery.BackupRecoveryService;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.management.ManagedStorageService;

public record RuntimeState(
        WorldArchiveConfig config,
        RuntimeStoragePaths storagePaths,
        WorldGitSnapshotStore git,
        RuntimeDestinationSelector selector,
        SerializedBackupCoordinator coordinator,
        BackupRecoveryService recovery,
        FileBackupImportService imports,
        ManagedStorageService storage) {
    /** A cancelled backup completes before its workers stop, so its permit is held until the world is idle. */
    public void releaseWhenIdle(ConfigurationGate.Permit permit, WorldId worldId) {
        coordinator.whenIdle(worldId).whenComplete((idle, failure) -> permit.close());
    }

    void close() {
        imports.close();
    }
}
