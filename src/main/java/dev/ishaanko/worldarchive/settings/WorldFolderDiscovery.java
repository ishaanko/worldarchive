package dev.ishaanko.worldarchive.settings;

import dev.ishaanko.worldarchive.recovery.RestoreWorkspace;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

// Saves and world folders may be links (launchers share saves), so each world is reported once by its real path.
public final class WorldFolderDiscovery {
    private static final String LEVEL_DATA_FILE = "level.dat";

    private WorldFolderDiscovery() {
    }

    public static List<Path> discover(Path savesDirectory) throws IOException {
        Path saves = savesDirectory.toAbsolutePath().normalize();
        if (!Files.isDirectory(saves)) {
            return List.of();
        }
        Set<Path> worlds = new TreeSet<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(saves.toRealPath())) {
            for (Path child : children) {
                // A restore's staging folder can hold a level.dat but is not a world yet.
                if (!child.getFileName().toString().startsWith(RestoreWorkspace.STAGING_PREFIX)) {
                    realWorld(child).ifPresent(worlds::add);
                }
            }
        }
        return List.copyOf(worlds);
    }

    public static boolean isDirectChild(Path savesDirectory, Path worldDirectory) {
        Path saves = savesDirectory.toAbsolutePath().normalize();
        return saves.equals(worldDirectory.toAbsolutePath().normalize().getParent());
    }

    public static Optional<Path> realWorld(Path candidate) {
        try {
            BasicFileAttributes levelData = Files.readAttributes(
                    candidate.resolve(LEVEL_DATA_FILE),
                    BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            return levelData.isRegularFile() && levelData.size() > 0
                    ? Optional.of(candidate.toRealPath())
                    : Optional.empty();
        } catch (IOException | SecurityException exception) {
            return Optional.empty();
        }
    }
}
