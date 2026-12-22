package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Path;
import java.util.Optional;

public record CreateBackupRequest(
        WorldId worldId,
        Path worldDirectory,
        String worldName,
        Optional<String> label,
        BackupTrigger trigger) {
    public CreateBackupRequest {
        worldDirectory = worldDirectory.toAbsolutePath().normalize();
        worldName = SafeText.require(worldName, "worldName", 255);
        label = label.map(value -> SafeText.require(value, "label", BackupManifest.MAXIMUM_LABEL_LENGTH));
    }
}
