package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Path;

// worldDirectory has links resolved, as settings and capture key the world; storageName is the listed name.
public record BackupWorldContext(
        WorldId worldId,
        Path worldDirectory,
        Path worldsDirectory,
        String storageName,
        String displayName) {
    public BackupWorldContext {
        worldDirectory = worldDirectory.toAbsolutePath().normalize();
        worldsDirectory = worldsDirectory.toAbsolutePath().normalize();
        SafeText.require(storageName, "storageName", BackupWorldSelection.MAXIMUM_NAME_LENGTH);
        SafeText.require(displayName, "displayName", BackupWorldSelection.MAXIMUM_NAME_LENGTH);
    }

    public boolean matches(BackupWorldSelection selection) {
        return worldsDirectory.equals(selection.worldsDirectory()) && storageName.equals(selection.storageName());
    }
}
