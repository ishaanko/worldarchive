package dev.ishaanko.worldarchive.config;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

public enum FolderOrigin {
    DEFAULT,
    // A missing chosen folder means its drive is away: never create a folder in its place.
    CHOSEN;

    public boolean listable(Path folder) {
        return Files.isDirectory(folder) || this == DEFAULT && Files.notExists(folder, LinkOption.NOFOLLOW_LINKS);
    }
}
