package dev.ishaanko.worldarchive.recovery;

import dev.ishaanko.worldarchive.support.FileSystemSafety;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// The game lists every saves folder that holds a level.dat, so a world is written one level down, where
// not even a crash leaves it listed.
public final class RestoreWorkspace {
    public static final String STAGING_PREFIX = ".worldarchive-restore-";

    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");

    private static final Duration STALE_STAGING_AGE = Duration.ofDays(1);

    private static final int MAXIMUM_DIRECTORY_NAME_CODE_POINTS = 96;

    private static final int MAXIMUM_NAME_ATTEMPTS = 10_000;

    private static final String DEFAULT_NAME = "Restored World";

    private static final String STAGED_WORLD = "world";

    // Microsoft's list of reserved names includes COM0 and LPT0.
    private static final Pattern WINDOWS_DEVICE_NAME = Pattern.compile("CON|PRN|AUX|NUL|CLOCK\\$|(COM|LPT)[0-9]");

    private static final ReentrantLock PUBLICATION_LOCK = new ReentrantLock();

    private final Path root;

    private RestoreWorkspace(Path root) {
        this.root = root;
    }

    static RestoreWorkspace open(Path worldsDirectory, Clock clock) throws IOException {
        Files.createDirectories(worldsDirectory);
        Path root = worldsDirectory.toRealPath();
        if (root.getParent() == null) {
            throw new IOException("The worlds folder " + root + " is the root of a drive; choose a folder in it.");
        }
        logStaleStaging(root, clock);
        return new RestoreWorkspace(root);
    }

    Path createStaging() throws IOException {
        return Files.createDirectory(Files.createTempDirectory(root, STAGING_PREFIX).resolve(STAGED_WORLD));
    }

    Path publish(Path staging, String requestedName, CancellableTask<?> task) throws Exception {
        String base = safeDirectoryName(requestedName);
        PUBLICATION_LOCK.lockInterruptibly();
        try {
            for (int index = 1; index <= MAXIMUM_NAME_ATTEMPTS; index++) {
                Path target = root.resolve(index == 1 ? base : appendSuffix(base, index));
                if (!root.equals(target.getParent())) {
                    throw new IOException("The restored world's name leads outside the worlds folder");
                }
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                try {
                    Path published = task.pointOfNoReturn(() -> move(staging, target));
                    removeEmptyStaging(staging.getParent());
                    return published;
                } catch (FileAlreadyExistsException taken) {
                }
            }
            throw new IOException("No free folder name is left for the restored world in " + root);
        } finally {
            PUBLICATION_LOCK.unlock();
        }
    }

    void delete(Path staging) throws IOException {
        Path target = stagingFolder(staging);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                    throws IOException {
                if (!FileSystemSafety.isOrdinaryDirectory(attributes)) {
                    Files.delete(directory);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException exception) throws IOException {
                if (exception != null) {
                    throw exception;
                }
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private Path stagingFolder(Path stagedWorld) throws IOException {
        Path world = stagedWorld.toAbsolutePath().normalize();
        Path folder = world.getParent();
        if (!world.getFileName().toString().equals(STAGED_WORLD) || folder == null
                || !root.equals(folder.getParent()) || !folder.getFileName().toString().startsWith(STAGING_PREFIX)) {
            throw new IOException("Refusing to remove " + world + ", which is not a restore staging folder");
        }
        return folder;
    }

    private static void removeEmptyStaging(Path folder) {
        try {
            Files.deleteIfExists(folder);
        } catch (IOException exception) {
            LOGGER.warn("Could not remove the empty folder {} after a restore: {}", folder, exception.toString());
        }
    }

    // A rename can report a failure after it happened, for example on a network share. The name was free under the
    // lock, so a target that exists with the staging folder gone is this restore.
    private static Path move(Path staging, Path target) throws IOException {
        try {
            return Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (FileAlreadyExistsException taken) {
            throw taken;
        } catch (IOException failure) {
            if (Files.notExists(staging, LinkOption.NOFOLLOW_LINKS)
                    && Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                return target;
            }
            throw failure;
        }
    }

    // Only logged: a folder is never deleted by its name alone.
    private static void logStaleStaging(Path root, Clock clock) {
        FileTime staleBefore = FileTime.from(clock.instant().minus(STALE_STAGING_AGE));
        try (DirectoryStream<Path> leftovers = Files.newDirectoryStream(root, STAGING_PREFIX + "*")) {
            for (Path leftover : leftovers) {
                if (Files.getLastModifiedTime(leftover, LinkOption.NOFOLLOW_LINKS).compareTo(staleBefore) < 0) {
                    LOGGER.warn("An unfinished restore left the folder {}. It may hold part of a world;"
                            + " delete it when no restore is running.", leftover);
                }
            }
        } catch (IOException exception) {
            LOGGER.warn("The worlds folder {} could not be checked for unfinished restores: {}",
                    root, exception.toString());
        }
    }

    static String safeDirectoryName(String requestedName) {
        String safe = Normalizer.normalize(requestedName, Normalizer.Form.NFKC)
                .replaceAll("[\\x00-\\x1F\\x7F<>:\"/\\\\|?*]", "_")
                .strip();
        String name = tidy(truncateCodePoints(tidy(safe), MAXIMUM_DIRECTORY_NAME_CODE_POINTS));
        String stem = name.split("\\.", 2)[0].toUpperCase(Locale.ROOT);
        return WINDOWS_DEVICE_NAME.matcher(stem).matches() ? "_" + name : name;
    }

    private static String tidy(String name) {
        int end = name.length();
        while (end > 0 && (name.charAt(end - 1) == '.' || name.charAt(end - 1) == ' ')) {
            end--;
        }
        return end == 0 ? DEFAULT_NAME : name.substring(0, end);
    }

    private static String appendSuffix(String base, int index) {
        String suffix = " (" + index + ")";
        return truncateCodePoints(base, MAXIMUM_DIRECTORY_NAME_CODE_POINTS - suffix.length()) + suffix;
    }

    private static String truncateCodePoints(String value, int maximum) {
        return value.codePointCount(0, value.length()) <= maximum
                ? value
                : value.substring(0, value.offsetByCodePoints(0, maximum));
    }
}
