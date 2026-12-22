package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Path;

/**
 * A world whose backups the screens show. {@code worldDirectory} has any link above or at it resolved, because the
 * settings and the capture key the world by it; {@code storageName} keeps the name the game lists, even for a link.
 */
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
