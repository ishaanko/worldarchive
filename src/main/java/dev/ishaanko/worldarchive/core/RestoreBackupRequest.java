package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.BackupId;
import java.nio.file.Path;

public record RestoreBackupRequest(
        BackupId sourceBackupId,
        Path worldsDirectory,
        String restoredWorldName) {
    public static final int MAXIMUM_NAME_LENGTH = 255;

    public RestoreBackupRequest {
        worldsDirectory = worldsDirectory.toAbsolutePath().normalize();
        if (restoredWorldName.isBlank()
                || restoredWorldName.length() > MAXIMUM_NAME_LENGTH
                || restoredWorldName.contains("/")
                || restoredWorldName.contains("\\")
                || restoredWorldName.equals(".")
                || restoredWorldName.equals("..")
                || restoredWorldName.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Restored world name is unsafe");
        }
    }
}
