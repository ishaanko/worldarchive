package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.core.WorldTree.FileState;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Minecraft's lock on an open world. The game writes {@code session.lock}, then locks it, then touches the other files.
 * A new state shows that a game opened the world. A game that is between the write and the lock looks closed with the
 * state it will keep, so a copy asks for the lock again when it is done.
 */
final class SessionLock {
    private static final int TRIES = 5;
    private static final long RETRY_MILLIS = 50;

    /**
     * Never closed: on POSIX, closing any channel on the file releases the lock that this process's own game holds.
     * Windows has no such rule and no file keys, and an open file there would keep the world from being deleted.
     * Guarded by itself.
     */
    private static final Map<Object, FileChannel> KEPT_OPEN = new HashMap<>();
    private final Path file;

    SessionLock(Path world) {
        this.file = world.resolve("session.lock");
    }

    /** Changes whenever a game opens the world. Empty when no game ever did. */
    Optional<FileState> state() throws IOException {
        try {
            return Optional.of(FileState.of(Files.readAttributes(file, BasicFileAttributes.class)));
        } catch (NoSuchFileException exception) {
            return Optional.empty();
        }
    }

    /** Asks again for a moment, because every world list that loads takes each lock briefly to see if it is free. */
    void requireNotHeldByAnotherProcess() throws IOException, InterruptedException {
        Holder holder = holder();
        for (int tries = 1; holder != Holder.NOBODY && tries < TRIES; tries++) {
            Thread.sleep(RETRY_MILLIS);
            holder = holder();
        }
        if (holder == Holder.ANOTHER_PROCESS) {
            throw new IOException("This world is open in another game window. Close it there, then try again.");
        }
    }

    private Holder holder() throws IOException {
        Optional<FileState> state = state();
        if (state.isEmpty()) {
            return Holder.NOBODY;
        }
        Object key = state.get().fileKey();
        if (key == null) {
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
                return holder(channel);
            }
        }
        synchronized (KEPT_OPEN) {
            FileChannel channel = KEPT_OPEN.get(key);
            if (channel == null) {
                channel = FileChannel.open(file, StandardOpenOption.READ);
                KEPT_OPEN.put(key, channel);
            }
            return holder(channel);
        }
    }

    /** Java can only ask by taking the lock, so it is given back at once. */
    private static Holder holder(FileChannel channel) throws IOException {
        try (FileLock lock = channel.tryLock(0, Long.MAX_VALUE, true)) {
            return lock == null ? Holder.ANOTHER_PROCESS : Holder.NOBODY;
        } catch (OverlappingFileLockException exception) {
            return Holder.THIS_PROCESS;
        }
    }

    private enum Holder {
        NOBODY, THIS_PROCESS, ANOTHER_PROCESS
    }
}
