package dev.ishaanko.worldarchive.storage.git;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import dev.ishaanko.worldarchive.support.Digests;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import jdk.jfr.consumer.RecordingStream;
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

    @Test
    void aCancelNeitherStopsTheFlushOfPlacedObjectsNorIsLost() throws Exception {
        GitLfsObjects lfs = new GitLfsObjects(repository());
        Set<Path> stored = new HashSet<>();
        for (int seed = 0; seed < 20; seed++) {
            stored.add(store(lfs, seed));
        }
        Thread.currentThread().interrupt();
        Set<Path> flushed = lfs.flushPlaced();

        assertTrue(Thread.interrupted());
        assertEquals(stored, flushed);
    }

    /**
     * The objects stay after a cancel and the next backup or download finds them there, so they must be on disk. An
     * interrupt that is still set, or that arrives while the flush runs, stops a flush that does not start again.
     */
    @Test
    void aCancelledDownloadIsFlushedAndStaysCancelled() throws Exception {
        GitLfsObjects lfs = new GitLfsObjects(repository());
        Thread downloader = Thread.currentThread();
        List<GitInterruptibleOperation<Void>> endings = List.of(
                () -> {
                    throw new InterruptedException();
                },
                () -> {
                    downloader.interrupt();
                    throw new ClosedByInterruptException();
                },
                () -> {
                    downloader.interrupt();
                    return null;
                });
        Set<Path> unflushed = new HashSet<>();
        Set<Path> flushed = ConcurrentHashMap.newKeySet();
        try (RecordingStream events = new RecordingStream()) {
            events.enable("jdk.FileForce").withThreshold(Duration.ZERO);
            events.onEvent("jdk.FileForce", event -> flushed.add(Path.of(event.getString("path"))));
            events.startAsync();
            for (int ending = 0; ending < endings.size(); ending++) {
                Set<Path> objects = new HashSet<>();
                int firstSeed = 300 * ending;
                GitInterruptibleOperation<Void> end = endings.get(ending);
                assertThrows(InterruptedException.class, () -> lfs.downloading(() -> {
                    objects.addAll(download(lfs, firstSeed));
                    return end.run();
                }), "ending " + ending);
                assertFalse(Thread.interrupted(), "the exception carries the cancel");
                unflushed.addAll(objects);
            }
            unflushed.addAll(cancelDuringTheFlush(lfs, 300 * endings.size()));
            events.stop();
        }
        // Windows cannot flush a folder.
        if (File.separatorChar == '/') {
            Set.copyOf(unflushed).forEach(object -> unflushed.add(object.getParent()));
        }
        unflushed.removeAll(flushed);
        assertEquals(Set.of(), unflushed);
    }

    /** On a busy computer the flush can end before the interrupt comes, so this tries until one comes in time. */
    private static Set<Path> cancelDuringTheFlush(GitLfsObjects lfs, int firstSeed) {
        Thread downloader = Thread.currentThread();
        Set<Path> objects = new HashSet<>();
        for (int attempt = 0; attempt < 20; attempt++) {
            int seed = firstSeed + 300 * attempt;
            AtomicBoolean ended = new AtomicBoolean();
            FutureTask<Boolean> interrupter = new FutureTask<>(() -> {
                // The downloader waits for the first time when it has started the flush.
                while (downloader.getState() != Thread.State.WAITING) {
                    if (ended.get()) {
                        return false;
                    }
                    Thread.onSpinWait();
                }
                downloader.interrupt();
                return true;
            });
            Exception outcome = assertThrows(Exception.class, () -> lfs.downloading(() -> {
                objects.addAll(download(lfs, seed));
                Thread.ofPlatform().daemon().start(interrupter);
                throw new GitStorageException("The remote does not have every object");
            }));
            ended.set(true);
            while (!interrupter.isDone()) {
                Thread.onSpinWait();
            }
            boolean interruptedAfterwards = Thread.interrupted();
            if (interrupter.resultNow() && !interruptedAfterwards) {
                assertInstanceOf(InterruptedException.class, outcome);
                return objects;
            }
        }
        return fail("No cancel during the flush came out as a cancel");
    }

    /** As Git LFS leaves its downloads: complete and in place, but not flushed. */
    private static Set<Path> download(GitLfsObjects lfs, int firstSeed) throws IOException {
        Set<Path> objects = new HashSet<>();
        for (int seed = firstSeed; seed < firstSeed + 300; seed++) {
            byte[] bytes = RegionFileBuilder.payload(100, seed);
            Path object = lfs.path(pointer(bytes).sha256());
            Files.createDirectories(object.getParent());
            objects.add(Files.write(object, bytes));
        }
        return objects;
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
