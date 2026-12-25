package dev.ishaanko.worldarchive.storage.git;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import dev.ishaanko.worldarchive.support.Digests;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How the LFS object store behaves when workers store at once, and when a backup stops part way. */
class GitLfsObjectsTest {
    @TempDir
    Path temporaryDirectory;

    /**
     * Two workers write one object: two files with equal bytes, or two regions with an equal
     * bucket. The first moves it into place and a reader opens it; the second must not replace
     * the file under the reader, which Windows refuses, and must leave nothing behind.
     */
    @Test
    void theSecondWriterOfAnObjectLeavesTheFirstCopyInPlace() throws Exception {
        GitRepository repository = repository();
        GitLfsObjects lfs = new GitLfsObjects(repository);
        byte[] bytes = RegionFileBuilder.payload(100_000, 1);
        GitLfsPointer pointer = pointer(bytes);
        CountDownLatch bothWriting = new CountDownLatch(2);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                Future<?> first = workers.submit(() -> store(lfs, pointer, bytes, bothWriting, releaseFirst));
                Future<?> second = workers.submit(() -> store(lfs, pointer, bytes, bothWriting, releaseSecond));
                assertTrue(bothWriting.await(10, TimeUnit.SECONDS));
                releaseFirst.countDown();
                first.get(10, TimeUnit.SECONDS);
                Path object = lfs.path(pointer.sha256());
                Object placed = Files.readAttributes(object, BasicFileAttributes.class).fileKey();
                try (InputStream reader = Files.newInputStream(object)) {
                    releaseSecond.countDown();
                    second.get(10, TimeUnit.SECONDS);
                    assertEquals(placed, Files.readAttributes(object, BasicFileAttributes.class).fileKey());
                    assertArrayEquals(bytes, reader.readAllBytes());
                }
            } finally {
                // A failed assertion must not leave a writer waiting, or closing the executor never returns.
                releaseFirst.countDown();
                releaseSecond.countDown();
            }
        }
        assertNoLeftovers(repository);
    }

    /** The next backup finds the objects of a failed one and reuses them, so it must also flush their names. */
    @Test
    void theNextFlushCoversWhatAFailedBackupPlaced() throws Exception {
        GitRepository repository = repository();
        GitLfsObjects lfs = new GitLfsObjects(repository);
        Path first = store(lfs, 1);
        Path blocked = lfs.path(pointer(RegionFileBuilder.payload(1_000, 2)).sha256());
        Files.createDirectories(blocked.resolve("in the way"));
        assertThrows(IOException.class, () -> store(lfs, 2));
        assertNoLeftovers(repository);

        Files.delete(blocked.resolve("in the way"));
        Files.delete(blocked);
        store(lfs, 1);
        assertEquals(Set.of(first, store(lfs, 2)), lfs.flushPlaced());
        assertEquals(Set.of(), lfs.flushPlaced());
    }

    @Test
    void theNextFlushCoversWhatACancelledBackupPlaced() throws Exception {
        GitRepository repository = repository();
        GitLfsObjects lfs = new GitLfsObjects(repository);
        Path first = store(lfs, 1);
        byte[] bytes = RegionFileBuilder.payload(1_000, 2);
        CountDownLatch writing = new CountDownLatch(1);
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> cancelled = workers.submit(
                    () -> store(lfs, pointer(bytes), bytes, writing, new CountDownLatch(1)));
            assertTrue(writing.await(10, TimeUnit.SECONDS));
            workers.shutdownNow();
            assertThrows(ExecutionException.class, () -> cancelled.get(10, TimeUnit.SECONDS));
        }
        assertFalse(Files.exists(lfs.path(pointer(bytes).sha256())));
        assertNoLeftovers(repository);

        assertEquals(Set.of(first, store(lfs, 3)), lfs.flushPlaced());
    }

    /** The cancel can also come too late to stop the flush, which then covers everything itself. */
    @Test
    void aCancelledFlushForgetsNothing() throws Exception {
        GitLfsObjects lfs = new GitLfsObjects(repository());
        Set<Path> stored = new HashSet<>();
        for (int seed = 0; seed < 20; seed++) {
            stored.add(store(lfs, seed));
        }
        Set<Path> flushed;
        Thread.currentThread().interrupt();
        try {
            flushed = lfs.flushPlaced();
        } catch (InterruptedException cancelled) {
            flushed = lfs.flushPlaced();
        } finally {
            Thread.interrupted();
        }
        assertEquals(stored, flushed);
    }

    private GitRepository repository() {
        return new GitRepository(new GitBackendSettings(true,
                temporaryDirectory.resolve("world.git"), FolderOrigin.DEFAULT, "git", "origin", Optional.empty(),
                GitDestinationConfig.DEFAULT_LFS_PATTERNS, Duration.ofSeconds(30), 4 * 1_024 * 1_024),
                new SystemGitCommandRunner());
    }

    private static GitLfsPointer pointer(byte[] bytes) {
        return new GitLfsPointer(Digests.hex(Digests.sha256().digest(bytes)), bytes.length);
    }

    private static Path store(GitLfsObjects lfs, int seed) throws Exception {
        byte[] bytes = RegionFileBuilder.payload(1_000, seed);
        lfs.store(ByteBuffer.wrap(bytes), pointer(bytes));
        return lfs.path(pointer(bytes).sha256());
    }

    private static void assertNoLeftovers(GitRepository repository) throws IOException {
        try (Stream<Path> left = Files.list(repository.temporaryFolder())) {
            assertEquals(List.of(), left.toList());
        }
    }

    /** Stores the object, writing its bytes and then waiting until the test lets this writer finish. */
    private static Void store(GitLfsObjects lfs, GitLfsPointer pointer, byte[] bytes, CountDownLatch writing,
            CountDownLatch release) throws Exception {
        lfs.place(pointer, channel -> {
            channel.write(ByteBuffer.wrap(bytes));
            writing.countDown();
            release.await();
        });
        return null;
    }
}
