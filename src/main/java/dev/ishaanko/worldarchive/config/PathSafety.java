package dev.ishaanko.worldarchive.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class PathSafety {
    private PathSafety() {
    }

    // A folder on a disconnected drive, also behind a link or Windows junction, comes back as written,
    // so an offline destination never stops the settings from loading.
    public static Path canonicalize(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Deque<Path> missing = new ArrayDeque<>();
        Path ancestor = absolute;
        while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
            Path fileName = ancestor.getFileName();
            if (fileName != null) {
                missing.push(fileName);
            }
            ancestor = ancestor.getParent();
        }
        if (ancestor == null) {
            return absolute;
        }
        Path canonical;
        try {
            canonical = ancestor.toRealPath();
        } catch (NoSuchFileException offline) {
            return absolute;
        }
        while (!missing.isEmpty()) {
            canonical = canonical.resolve(missing.pop());
        }
        return canonical.normalize();
    }

    public static List<Path> canonicalizeAll(Collection<Path> paths) throws IOException {
        Set<Path> canonical = new LinkedHashSet<>();
        for (Path path : paths) {
            canonical.add(canonicalize(path));
        }
        return List.copyOf(canonical);
    }

    public static Optional<Path> nearestExisting(Path path) {
        Path existing = path.toAbsolutePath().normalize();
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        return Optional.ofNullable(existing);
    }

    // Compared as written and canonical: a path typed inside a world is refused even if a link there leads out.
    public static Path requireOutsideWorlds(Path destination, Collection<Path> canonicalWorlds) throws IOException {
        Path written = destination.toAbsolutePath().normalize();
        Path canonical = canonicalize(written);
        for (Path world : canonicalWorlds) {
            if (canonical.startsWith(world) || written.startsWith(world)) {
                throw new IOException("Backup destination must not be inside a source world: "
                        + canonical + " is inside " + world);
            }
        }
        return canonical;
    }
}
