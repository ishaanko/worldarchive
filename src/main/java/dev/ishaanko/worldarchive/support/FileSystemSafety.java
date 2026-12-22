package dev.ishaanko.worldarchive.support;

import java.nio.file.attribute.BasicFileAttributes;

/**
 * Pass attributes read with NOFOLLOW_LINKS: a symbolic link then is neither a file nor a folder, and on Windows every
 * other reparse point, such as a junction, reports {@code isOther()}.
 */
public final class FileSystemSafety {
    private FileSystemSafety() {
    }

    public static boolean isOrdinaryDirectory(BasicFileAttributes attributes) {
        return attributes.isDirectory() && !attributes.isOther();
    }

    public static boolean isOrdinaryRegularFile(BasicFileAttributes attributes) {
        return attributes.isRegularFile();
    }
}
