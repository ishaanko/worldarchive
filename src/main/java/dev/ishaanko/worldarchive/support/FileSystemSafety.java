package dev.ishaanko.worldarchive.support;

import java.nio.file.attribute.BasicFileAttributes;

// Pass attributes read with NOFOLLOW_LINKS; on Windows a junction then reports isOther().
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
