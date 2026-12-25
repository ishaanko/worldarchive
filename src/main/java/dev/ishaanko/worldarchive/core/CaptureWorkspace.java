package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.support.FileSystemSafety;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The private folders that hold captures. Each process locks {@code <owner>.lock} beside its folder for as long as it
 * runs, so another game instance can tell a capture in use from one that a crash left behind.
 */
final class CaptureWorkspace {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final String LOCK_SUFFIX = ".lock";

    private static final Pattern OWNER_ID = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /** WorldArchive 0.3.9 named a capture {@code .capture-<id>} and kept an owner marker file beside it. */
    private static final Pattern LEGACY_CAPTURE = Pattern.compile(
            "\\.capture-" + OWNER_ID.pattern() + "(\\.worldarchive-owner)?");

    /** Never open the lock file of one of these again: closing any channel on it releases this process's POSIX lock. */
    private static final Set<String> LOCAL_OWNERS = ConcurrentHashMap.newKeySet();

    /** The locks of ended games whose exit backups this process finishes. Never closed, so no other instance does. */
    private static final Set<FileChannel> ADOPTED = ConcurrentHashMap.newKeySet();
    private final Path root;

    /** Set once {@link #ownerLock} is held. Guarded by this. */
    private String owner;

    /** Guarded by this, and never closed: the lock must last as long as the process. */
    private FileChannel ownerLock;

    CaptureWorkspace(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    Lease open(Path world, BackupId backupId) throws IOException {
        requireOutside(world);
        Path capture = ownFolder().resolve(backupId.toString());
        Files.createDirectory(capture);
        return new Lease(capture);
    }

    ExitRecord beginExitRecord(BackupId backupId) throws IOException {
        return ExitRecord.begin(ownFolder(), backupId);
    }

    /** Removes what ended games left behind, but for the exit backups that they did not finish. */
    List<ExitRecord> removeAbandoned() throws IOException {
        List<ExitRecord> unfinished = new ArrayList<>();
        List<Path> entries;
        try (Stream<Path> listed = Files.list(root)) {
            entries = listed.toList();
        } catch (NoSuchFileException exception) {
            return unfinished;
        }
        IOException failure = null;
        for (Path entry : entries) {
            try {
                removeIfAbandoned(entry, unfinished);
            } catch (IOException exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }
        if (failure != null) {
            LOGGER.warn("Old world copies could not be removed", failure);
        }
        return unfinished;
    }

    private void removeIfAbandoned(Path entry, List<ExitRecord> unfinished) throws IOException {
        String name = entry.getFileName().toString();
        if (LEGACY_CAPTURE.matcher(name).matches()) {
            FileSystemSafety.deleteTree(entry);
            return;
        }
        String entryOwner = name.endsWith(LOCK_SUFFIX)
                ? name.substring(0, name.length() - LOCK_SUFFIX.length())
                : "";
        if (!OWNER_ID.matcher(entryOwner).matches() || LOCAL_OWNERS.contains(entryOwner)) {
            return;
        }
        FileChannel channel;
        try {
            channel = FileChannel.open(entry, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException exception) {
            return;
        }
        try {
            if (!tryLock(channel)) {
                return;
            }
            List<ExitRecord> exits = ExitRecord.in(root.resolve(entryOwner));
            if (!exits.isEmpty()) {
                LOCAL_OWNERS.add(entryOwner);
                ADOPTED.add(channel);
                unfinished.addAll(exits);
                return;
            }
            FileSystemSafety.deleteTree(root.resolve(entryOwner));
            // Delete the lock file while holding it, so no instance sees a half-removed owner.
            Files.deleteIfExists(entry);
        } finally {
            if (!ADOPTED.contains(channel)) {
                channel.close();
            }
        }
    }

    private static boolean tryLock(FileChannel channel) {
        try {
            return channel.tryLock() != null;
        } catch (IOException | OverlappingFileLockException exception) {
            return false;
        }
    }

    private synchronized Path ownFolder() throws IOException {
        if (ownerLock == null) {
            Files.createDirectories(root);
            // A new name for each try, so what a failed try leaves behind cannot block the next one.
            String candidate = UUID.randomUUID().toString();
            Path lockFile = root.resolve(candidate + LOCK_SUFFIX);
            // Before the file exists, so a cleanup in this process never opens it.
            LOCAL_OWNERS.add(candidate);
            FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                // Cancelling a backup interrupts this thread, which closes the channel and fails the lock.
                channel.lock();
            } catch (IOException | RuntimeException exception) {
                try (channel) {
                    Files.deleteIfExists(lockFile);
                } catch (IOException cleanupFailure) {
                    exception.addSuppressed(cleanupFailure);
                }
                throw exception;
            }
            owner = candidate;
            ownerLock = channel;
        }
        // Created again if someone deleted it while the game ran.
        return Files.createDirectories(root.resolve(owner));
    }

    private void requireOutside(Path world) throws IOException {
        Path normalized = world.toAbsolutePath().normalize();
        if (normalized.startsWith(root) || root.startsWith(normalized)) {
            throw overlap();
        }
        Files.createDirectories(root);
        Path realWorld = world.toRealPath();
        Path realRoot = root.toRealPath();
        if (realWorld.startsWith(realRoot) || realRoot.startsWith(realWorld)) {
            throw overlap();
        }
    }

    private IOException overlap() {
        return new IOException("The capture folder " + root + " overlaps the world folder, so the world "
                + "cannot be copied safely. Keep the WorldArchive folder outside the saves folder.");
    }

    record Lease(Path path) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            FileSystemSafety.deleteTree(path);
        }

        void closeAfterFailure(Throwable failure) {
            try {
                close();
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
    }
}
