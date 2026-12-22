package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.SafeText;
import java.nio.file.Path;

/** A world as the game lists it, before WorldArchive knows its identity. Links in the paths are not resolved. */
public record BackupWorldSelection(
        Path worldDirectory,
        Path worldsDirectory,
        String storageName,
        String displayName) {
    public static final int MAXIMUM_NAME_LENGTH = 255;

    public BackupWorldSelection {
        worldDirectory = worldDirectory.toAbsolutePath().normalize();
        worldsDirectory = worldsDirectory.toAbsolutePath().normalize();
        SafeText.require(storageName, "storageName", MAXIMUM_NAME_LENGTH);
        SafeText.require(displayName, "displayName", MAXIMUM_NAME_LENGTH);
        if (!worldsDirectory.equals(worldDirectory.getParent())) {
            throw new IllegalArgumentException("The selected world must be a direct child of the worlds directory");
        }
        Path fileName = worldDirectory.getFileName();
        if (fileName == null || !storageName.equals(fileName.toString())) {
            throw new IllegalArgumentException("The storage name does not match the selected world directory");
        }
    }
}
