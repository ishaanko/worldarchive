package dev.ishaanko.worldarchive.storage.git;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;

// Lock order: the in-game fair lock per path, then the file lock that covers another running game.
final class GitRepositoryLock {
    private static final ConcurrentMap<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    private static final long RETRY_MILLIS = 25;

    private GitRepositoryLock() {
    }

    static <T> T withLock(Path repository, Duration crossProcessWait, GitInterruptibleOperation<T> work)
            throws IOException, InterruptedException, GitStorageException {
        Path key = repository.toAbsolutePath().normalize();
        ReentrantLock lock = LOCKS.computeIfAbsent(key, ignored -> new ReentrantLock(true));
        if (lock.isHeldByCurrentThread()) {
            return work.run();
        }
        lock.lockInterruptibly();
        try {
            Path lockFile = key.resolveSibling(key.getFileName() + ".worldarchive.lock");
            try (FileChannel channel = FileChannel.open(
                            lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    FileLock ignored = acquire(channel, crossProcessWait)) {
                return work.run();
            }
        } finally {
            lock.unlock();
        }
    }

    private static FileLock acquire(FileChannel channel, Duration wait)
            throws IOException, InterruptedException, GitStorageException {
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) {
                    return lock;
                }
            } catch (OverlappingFileLockException _) {
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new GitStorageException(
                        "Another program is using this backup repository. Close it and try again.");
            }
            Thread.sleep(RETRY_MILLIS);
        }
    }
}
