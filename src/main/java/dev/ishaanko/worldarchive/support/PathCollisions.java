package dev.ishaanko.worldarchive.support;

import java.util.HashMap;
import java.util.Map;

/** Refuses paths that Windows or macOS would treat as one, because they ignore letter case and Unicode form. */
public final class PathCollisions {
    private final Map<String, Boolean> seenAsFile = new HashMap<>();

    /** @throws IllegalArgumentException when an earlier path names the same file or folder */
    public void add(String path, boolean isFile) {
        for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
            if (Boolean.TRUE.equals(seenAsFile.putIfAbsent(PortablePath.collisionKey(path.substring(0, slash)), false))) {
                throw new IllegalArgumentException(
                        "Path \"" + path + "\" needs a folder where a file of the same name is");
            }
        }
        if (seenAsFile.putIfAbsent(PortablePath.collisionKey(path), isFile) != null) {
            throw new IllegalArgumentException(
                    "Path \"" + path + "\" collides with another path on Windows or macOS");
        }
    }
}
