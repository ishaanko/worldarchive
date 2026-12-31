package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.support.AtomicFiles;
import dev.ishaanko.worldarchive.support.FileSystemSafety;
import dev.ishaanko.worldarchive.support.LockedFile;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One world's archives. Every change runs under {@link #locked}, so a sweep never removes what another game is writing. */
final class ZipFolder {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final String LOCK_NAME = ".worldarchive";
    /** {@code .importing} and the guard file are leftovers of 0.3.9. */
    private static final Pattern LEFTOVER = Pattern.compile("(.+?)(?:\\.sha256)?\\.(?:partial|importing)");
    private static final String OLD_GUARD_NAME = ".worldarchive.guard";
    private static final Pattern CHECKSUM_LINE = Pattern.compile("([0-9a-f]{64})  [^\\r\\n]+(?:\\r?\\n)?");
    private static final int MAXIMUM_CHECKSUM_BYTES = 4_096;
    private static final int ATTEMPTS = 5;
    private static final long RETRY_MILLIS = 200;

    private final Path path;
    private final LockedFile lock;

    ZipFolder(Path path) {
        this.path = path;
        this.lock = new LockedFile(path.resolve(LOCK_NAME));
    }

    <T> T locked(LockedFile.IoSupplier<T> operation) throws IOException {
        return lock.withLock(operation);
    }

    /** Keeps a checksum file whose archive is missing: a sync client may deliver the archive later. */
    void sweep() {
        try (DirectoryStream<Path> leftovers = Files.newDirectoryStream(path, ZipFolder::isLeftover)) {
            for (Path leftover : leftovers) {
                try {
                    deleteIfExists(leftover);
                } catch (IOException exception) {
                    LOGGER.warn("Could not delete the leftover file {}: {}", leftover, exception.toString());
                }
            }
        } catch (IOException exception) {
            LOGGER.warn("Could not look for leftover files in {}: {}", path, exception.toString());
        }
    }

    private static boolean isLeftover(Path file) {
        String name = file.getFileName().toString();
        Matcher partial = LEFTOVER.matcher(name);
        boolean ours = name.equals(OLD_GUARD_NAME)
                || partial.matches() && ManagedZipArchive.backupId(partial.group(1)).isPresent();
        return ours && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
    }

    /** The rename of the archive is the moment the backup exists. */
    static void publish(ManagedZipArchive archive, String sha256) throws IOException {
        if (Files.exists(archive.archive(), LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(archive.archive().toString());
        }
        try {
            writeAndFlush(archive.checksumPartial(), sha256 + "  " + archive.name() + "\n");
            retrying(() -> Files.move(archive.checksumPartial(), archive.checksum(), StandardCopyOption.ATOMIC_MOVE));
            retrying(() -> Files.move(archive.partial(), archive.archive(), StandardCopyOption.ATOMIC_MOVE));
        } catch (IOException | RuntimeException failure) {
            deleteAfterFailure(failure, archive.checksumPartial());
            deleteAfterFailure(failure, archive.checksum());
            throw failure;
        }
        AtomicFiles.flushDirectory(archive.folder());
    }

    private static void writeAndFlush(Path file, String text) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            channel.write(StandardCharsets.UTF_8.encode(text));
            channel.force(true);
        }
    }

    static Optional<String> readChecksum(Path checksum) throws IOException {
        try (InputStream input = Files.newInputStream(checksum, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAXIMUM_CHECKSUM_BYTES);
            Matcher line = CHECKSUM_LINE.matcher(new String(bytes, StandardCharsets.UTF_8));
            return line.matches() ? Optional.of(line.group(1)) : Optional.empty();
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        }
    }

    static boolean deleteIfExists(Path file) throws IOException {
        return retrying(() -> FileSystemSafety.deleteIfExists(file));
    }

    static <F extends Throwable> F deleteAfterFailure(F failure, Path file) {
        try {
            deleteIfExists(file);
        } catch (IOException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
        return failure;
    }

    /** Windows refuses to rename or delete a file while a virus scanner or a sync client holds it. */
    private static <T> T retrying(LockedFile.IoSupplier<T> action) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                return action.get();
            } catch (FileSystemException exception) {
                boolean inUse = exception instanceof AccessDeniedException
                        || exception.getClass() == FileSystemException.class;
                if (!inUse || attempt == ATTEMPTS || !System.getProperty("os.name").startsWith("Windows")) {
                    throw exception;
                }
                try {
                    Thread.sleep(RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw exception;
                }
            }
        }
    }
}
