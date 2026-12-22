package dev.ishaanko.worldarchive.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.core.CaptureKind;
import dev.ishaanko.worldarchive.core.CreateBackupRequest;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConcurrencyEndToEndTest {
    @TempDir
    Path root;

    private final CountDownLatch capturing = new CountDownLatch(1);

    private final CountDownLatch release = new CountDownLatch(1);

    private final AtomicInteger levelCopies = new AtomicInteger();

    private Engine engine;

    @AfterEach
    void closeEngine() throws Exception {
        release.countDown();
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    void oneWorldsBackupDoesNotWaitForAnotherWorld() throws Exception {
        engine = start(holdFirstCapture());
        TestWorld slow = TestWorld.create(engine, "Slow");
        TestWorld fast = TestWorld.create(engine, "Fast");

        CompletableFuture<BackupResult> held = backup(slow);
        assertTrue(capturing.await(Engine.TIMEOUT.toSeconds(), TimeUnit.SECONDS));
        BackupResult finished = backup(fast).get(Engine.TIMEOUT.toSeconds(), TimeUnit.SECONDS);

        assertEquals(BackupStatus.SUCCESS, finished.status());
        assertFalse(held.isDone());
        release.countDown();
        assertEquals(BackupStatus.SUCCESS, held.get(Engine.TIMEOUT.toSeconds(), TimeUnit.SECONDS).status());
    }

    /** The player quits while a scheduled capture still copies: the exit capture waits for it instead of failing. */
    @Test
    void aSecondCaptureOfTheSameWorldWaitsForTheFirstAndBothSucceed() throws Exception {
        engine = start(holdFirstCapture());
        TestWorld world = TestWorld.create(engine, "Quitting");
        CountDownLatch exitStarted = new CountDownLatch(1);
        CountDownLatch exitCaptured = new CountDownLatch(1);

        CompletableFuture<BackupResult> scheduled = backup(world);
        assertTrue(capturing.await(Engine.TIMEOUT.toSeconds(), TimeUnit.SECONDS));
        CompletableFuture<BackupResult> exit = engine.coordinator.createBackup(
                new CreateBackupRequest(
                        world.id(), world.path(), world.name(), Optional.empty(), BackupTrigger.WORLD_EXIT),
                CaptureKind.CLOSED_WORLD, exitCaptured::countDown, progress -> exitStarted.countDown());
        assertTrue(exitStarted.await(Engine.TIMEOUT.toSeconds(), TimeUnit.SECONDS));

        assertFalse(exitCaptured.await(100, TimeUnit.MILLISECONDS));
        release.countDown();
        assertEquals(BackupStatus.SUCCESS, Engine.await(scheduled).status());
        assertEquals(BackupStatus.SUCCESS, Engine.await(exit).status());
        assertEquals(2, engine.records(world.id()).size());
    }

    @Test
    void cancellingABackupThatWaitsForTheWorldNeverCapturesItAndTheNextBackupRuns() throws Exception {
        engine = start(holdFirstCapture());
        TestWorld world = TestWorld.create(engine, "Queued");
        CompletableFuture<BackupResult> first = backup(world);
        assertTrue(capturing.await(Engine.TIMEOUT.toSeconds(), TimeUnit.SECONDS));
        CompletableFuture<BackupResult> waiting = backup(world);

        assertTrue(waiting.cancel(true));
        release.countDown();

        assertEquals(BackupStatus.SUCCESS, first.get(Engine.TIMEOUT.toSeconds(), TimeUnit.SECONDS).status());
        assertTrue(waiting.isCancelled());
        engine.clock.advance(Duration.ofMinutes(1));
        assertEquals(BackupStatus.SUCCESS, engine.backupNow(world, BackupTrigger.MANUAL).status());
        assertEquals(2, levelCopies.get());
        assertEquals(2, engine.records(world.id()).size());
    }

    /** Holds the first copy of level.dat until the test releases it, and counts every copy of it. */
    private SourceCaptureObserver holdFirstCapture() {
        return new SourceCaptureObserver() {
            @Override
            public void beforeFileCopy(Path relativePath) throws InterruptedException {
                if (relativePath.toString().equals("level.dat") && levelCopies.incrementAndGet() == 1) {
                    capturing.countDown();
                    release.await();
                }
            }
        };
    }

    private CompletableFuture<BackupResult> backup(TestWorld world) {
        return engine.backup(world, BackupTrigger.MANUAL, Optional.empty()).toCompletableFuture();
    }

    private Engine start(SourceCaptureObserver observer) {
        return new Engine(
                root,
                new Engine.TestClock(Instant.parse("2026-09-01T12:00:00Z")),
                Engine.defaultConfig(),
                observer);
    }
}
