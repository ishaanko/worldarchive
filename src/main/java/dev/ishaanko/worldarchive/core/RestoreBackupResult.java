package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Path;

public record RestoreBackupResult(WorldId restoredWorldId, Path restoredWorldDirectory) {
    public RestoreBackupResult {
        restoredWorldDirectory = restoredWorldDirectory.toAbsolutePath().normalize();
    }
}
