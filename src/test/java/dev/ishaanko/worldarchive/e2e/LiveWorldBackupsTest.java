package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.TestWorld.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.core.CreateBackupRequest;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.runtime.BackgroundReports;
import dev.ishaanko.worldarchive.runtime.LiveServer;
import dev.ishaanko.worldarchive.runtime.LiveWorldBackups;
import dev.ishaanko.worldarchive.runtime.Notice;
import dev.ishaanko.worldarchive.runtime.WorldIdentityResolver;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LiveWorldBackupsTest {
    private static final Duration SCHEDULE = Duration.ofMinutes(30);
    private static final String PLAYER = "playerdata/3f1a2b.dat";
    private static final String CHUNKS = "region/r.0.0.mca";
    private static final int PLAYER_BYTES = 2_048;
    private static final int CHUNKS_BYTES = 256 * 1_024;

    @TempDir
    Path root;

    private final AtomicLong nanos = new AtomicLong();
    private final Reports reports = new Reports();
    private final CountDownLatch copying = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private CompletableFuture<BackupResult> waiting;
    private Engine engine;
    private WorldIdentityResolver resolver;
    private LiveWorldBackups live;

    @AfterEach
    void close() throws Exception {
        release.countDown();
        if (live != null) {
            live.close();
        }
        if (engine != null) {
            engine.close();
        }
    }

    /** The player turned autosave off with /save-off: a backup pauses it too, and leaves it off. */
    @Test
    void aBackupOfTheOpenWorldSavesItFirstAndLeavesAutosaveAsThePlayerHadIt() throws Exception {
        start(Engine.defaultConfig(), SourceCaptureObserver.NONE);
        FakeServer server = new FakeServer(TestWorld.create(engine, "Open"));
        server.autoSave = false;
        BackupWorldContext world = open(server);

        CompletableFuture<BackupResult> backup = backUp(world);
        server.runTasks();
        BackupResult result = await(backup);
        awaitIdle();
        server.runTasks();

        assertEquals(BackupStatus.SUCCESS, result.status());
        assertEquals(1, server.saves);
        assertEquals(List.of(false, false), server.autoSaveChanges);
        TestWorld.assertSameFiles(server.world.files(), restore(result.backupId()));
    }

    /**
     * A second backup is requested just as the first one hands autosave back to the server. It is
     * refused until autosave is back, so it never takes the paused autosave for the player's own.
     */
    @Test
    void aBackupRequestedWhileAutosaveComesBackLeavesAutosaveAsThePlayerHadIt() throws Exception {
        start(Engine.defaultConfig(), SourceCaptureObserver.NONE);
        FakeServer server = new FakeServer(TestWorld.create(engine, "Race"));
        BackupWorldContext world = open(server);
        CompletableFuture<BackupResult> first = backUp(world);
        AtomicReference<CompletableFuture<BackupResult>> second = new AtomicReference<>();
        // The first task a worker hands to the server gives autosave back; the request lands right before it.
        server.beforeNextWorkerTask = () -> second.set(backUp(world));

        server.runTasks();
        assertEquals(BackupStatus.SUCCESS, await(first).status());
        server.runTasks();
        CompletableFuture<BackupResult> third = backUp(world);
        server.runTasks();
        assertEquals(BackupStatus.SUCCESS, await(third).status());
        awaitIdle();
        server.runTasks();

        assertEquals(List.of(false, true, false, true), server.autoSaveChanges);
        ExecutionException refused = assertThrows(ExecutionException.class, () -> await(second.get()));
        assertTrue(refused.getCause().getMessage().contains("still copying"), refused.getCause().getMessage());
    }

    /**
     * The player moves items into a chest and pauses before the player file is copied: with autosave off the game
     * writes the player without the items, but not the chunk with the chest.
     */
    @Test
    void aPlayerFileWrittenAfterTheSaveIsNeverBackedUpWithOlderChunks() throws Exception {
        FakeServer server = aServerThatPausesOnce("Paused");

        CompletableFuture<BackupResult> backup = backUp(open(server));
        BackupResult result = server.runTasksUntilDone(backup);
        awaitIdle();
        server.runTasks();

        assertEquals(BackupStatus.SUCCESS, result.status());
        Map<String, byte[]> restored = TestWorld.filesOf(restore(result.backupId()));
        assertArrayEquals(bytes(PLAYER_BYTES, 100 + server.saves), restored.get(PLAYER));
        assertArrayEquals(bytes(CHUNKS_BYTES, 100 + server.saves), restored.get(CHUNKS));
        assertEquals(2, server.saves);
        assertEquals(List.of(false, true), server.autoSaveChanges);
    }

    @Test
    void aSaveThatFailsMakesNoBackupAndGivesAutosaveBack() throws Exception {
        start(Engine.defaultConfig(), SourceCaptureObserver.NONE);
        FakeServer server = new FakeServer(TestWorld.create(engine, "Full disk"));
        server.duringSave = () -> {
            throw new IOException("the disk is full");
        };
        CompletableFuture<BackupResult> backup = backUp(open(server));

        ExecutionException failure = assertThrows(ExecutionException.class, () -> server.runTasksUntilDone(backup));
        awaitIdle();
        server.runTasks();

        String message = failure.getCause().getMessage();
        assertTrue(message.startsWith("The world could not be saved, so no backup was made."), message);
        assertTrue(message.contains("the disk is full"), message);
        assertTrue(server.autoSave);
        assertEquals(1, server.saves);
        assertTrue(engine.records(server.world.id()).isEmpty());
    }

    /** FAT32 keeps times in steps of 2 seconds, so a write right after the save could look like the save's own. */
    @Test
    void aWriteRightAfterTheSaveIsNoticedOnADiskWithCoarseTimes() throws Exception {
        FakeServer server = aServerThatPausesOnce("Coarse times");
        server.coarseTimes = true;

        BackupResult result = server.runTasksUntilDone(backUp(open(server)));

        assertEquals(2, server.saves);
        Map<String, byte[]> restored = TestWorld.filesOf(restore(result.backupId()));
        assertArrayEquals(bytes(PLAYER_BYTES, 102), restored.get(PLAYER));
        assertArrayEquals(bytes(CHUNKS_BYTES, 102), restored.get(CHUNKS));
    }

    /** The pause that most backups see: the player file is already copied, so the save still stands. */
    @Test
    void aPauseAfterThePlayerFileWasCopiedCostsNoSecondSave() throws Exception {
        AtomicReference<FakeServer> game = new AtomicReference<>();
        start(Engine.defaultConfig(), beforeCopyOf(CHUNKS, () -> game.get().writePlayer(999)));
        FakeServer server = new FakeServer(TestWorld.create(engine, "Paused late"));
        game.set(server);

        BackupResult result = server.runTasksUntilDone(backUp(open(server)));

        assertEquals(BackupStatus.SUCCESS, result.status());
        assertEquals(1, server.saves);
        Map<String, byte[]> restored = TestWorld.filesOf(restore(result.backupId()));
        assertArrayEquals(bytes(PLAYER_BYTES, 101), restored.get(PLAYER));
        assertArrayEquals(bytes(CHUNKS_BYTES, 101), restored.get(CHUNKS));
    }

    @Test
    void aWorldThatChangesAfterEverySaveGetsThreeSavesAndNoBackup() throws Exception {
        AtomicReference<FakeServer> game = new AtomicReference<>();
        AtomicInteger seed = new AtomicInteger(1_000);
        start(Engine.defaultConfig(), beforeCopyOf(PLAYER, () -> game.get().writePlayer(seed.incrementAndGet())));
        FakeServer server = new FakeServer(TestWorld.create(engine, "Busy"));
        game.set(server);
        CompletableFuture<BackupResult> backup = backUp(open(server));

        ExecutionException failure = assertThrows(
                ExecutionException.class, () -> server.runTasksUntilDone(backup));
        awaitIdle();
        server.runTasks();

        assertTrue(failure.getCause().getMessage().contains("The world changed"), failure.toString());
        assertEquals(3, server.saves);
        assertEquals(List.of(false, true), server.autoSaveChanges);
        assertTrue(engine.records(server.world.id()).isEmpty());
    }

    /** The player quits while the copy waits for a new save, so only the final save of the closing world is left. */
    @Test
    void quittingWhileTheCopyWaitsForANewSaveBacksUpTheFinalState() throws Exception {
        FakeServer server = waitingForANewSave("Quit in retry");
        CompletableFuture<BackupResult> manual = waiting;

        stop(server, true);

        assertEquals(BackupStatus.SUCCESS, await(manual).status());
        assertEquals("screen.worldarchive.notice.exit_done", reports.exitOutcome.get(30, TimeUnit.SECONDS).key());
        awaitIdle();
        assertEquals(1, server.saves);
        TestWorld.assertSameFiles(server.world.files(), restore(await(manual).backupId()));
    }

    @Test
    void aCrashWhileTheCopyWaitsForANewSaveEndsTheBackup() throws Exception {
        FakeServer server = waitingForANewSave("Crash in retry");

        stop(server, false);

        ExecutionException failure = assertThrows(ExecutionException.class, () -> await(waiting));
        assertTrue(failure.getCause().getMessage().contains("The world closed"), failure.toString());
        awaitIdle();
        assertTrue(engine.records(server.world.id()).isEmpty());
    }

    /** The copy outlasts the wait of the server that opens the world again, so that server writes the world. */
    @Test
    void aManualBackupStillCopyingWhenTheWorldIsOpenedAgainFails() throws Exception {
        start(Engine.defaultConfig(), holdThePlayerFile());
        FakeServer server = new FakeServer(TestWorld.create(engine, "Opened again"));
        CompletableFuture<BackupResult> manual = backUp(open(server));
        server.runTasks();
        assertTrue(copying.await(30, TimeUnit.SECONDS));

        stop(server, true);
        openAgainWithoutWaiting(server);
        release.countDown();

        ExecutionException failure = assertThrows(ExecutionException.class, () -> await(manual));
        assertTrue(failure.getCause().getMessage().contains("opened again"), failure.toString());
    }

    @Test
    void anExitBackupStillCopyingWhenTheWorldIsOpenedAgainFailsAndSaysWhy() throws Exception {
        start(Engine.defaultConfig(), holdThePlayerFile());
        FakeServer server = new FakeServer(TestWorld.create(engine, "Opened after exit"));
        open(server);
        stop(server, true);
        assertTrue(copying.await(30, TimeUnit.SECONDS));

        openAgainWithoutWaiting(server);
        release.countDown();

        Notice outcome = reports.exitOutcome.get(30, TimeUnit.SECONDS);
        assertEquals("screen.worldarchive.notice.exit_not_made", outcome.key());
        assertTrue(outcome.arguments().getFirst().contains("opened again"), outcome.arguments().toString());
        assertTrue(engine.records(server.world.id()).isEmpty());
    }

    /** The new server gives up its wait before the worker of the exit backup even started its copy. */
    @Test
    void anExitBackupThatStartsItsCopyAfterTheWorldWasOpenedAgainFails() throws Exception {
        start(Engine.defaultConfig(), SourceCaptureObserver.NONE);
        reports.whenExitStarts = () -> release.await();
        FakeServer server = new FakeServer(TestWorld.create(engine, "Slow worker"));
        open(server);
        stop(server, true);

        openAgainWithoutWaiting(server);
        release.countDown();

        assertEquals("screen.worldarchive.notice.exit_not_made",
                reports.exitOutcome.get(30, TimeUnit.SECONDS).key());
        assertTrue(engine.records(server.world.id()).isEmpty());
    }

    /** The copy of the first session is spoiled, but the second one ended with its own final save. */
    @Test
    void theNextExitBackupSucceedsWhileTheSpoiledCopyOfTheSessionBeforeStillRuns() throws Exception {
        start(Engine.defaultConfig(), holdThePlayerFile());
        FakeServer first = new FakeServer(TestWorld.create(engine, "Two sessions"));
        open(first);
        stop(first, true);
        assertTrue(copying.await(30, TimeUnit.SECONDS));
        openAgainWithoutWaiting(first);

        FakeServer second = new FakeServer(first.world);
        open(second);
        second.writePlayer(1_000);
        stop(second, true);
        release.countDown();
        awaitIdle();

        BackupRecord exit = onlyRecord(second.world.id());
        TestWorld.assertSameFiles(second.world.files(), restore(exit.manifest().backupId()));
    }

    /** The game fires no stopped event when its final save throws; the wait for that server must not go on. */
    @Test
    void openingAWorldEndsTheWaitForAServerThatNeverReportedItsStop() throws Exception {
        FakeServer server = waitingForANewSave("Vanished in retry");

        live.starting(new FakeServer(server.world));

        assertThrows(ExecutionException.class, () -> await(waiting));
    }

    @Test
    void aCancelWhileTheCopyWaitsForANewSaveNeedsNoSaveAndGivesAutosaveBack() throws Exception {
        FakeServer server = waitingForANewSave("Cancel in retry");

        assertTrue(waiting.cancel(true));
        awaitIdle();
        server.runTasks();

        assertEquals(1, server.saves);
        assertEquals(List.of(false, true), server.autoSaveChanges);
        assertTrue(engine.records(server.world.id()).isEmpty());
        assertNoWorldCopies(engine.storage.resolve("capture-temp"));
    }

    @Test
    void theWorldExitBackupCopiesTheWorldAfterItsFinalSave() throws Exception {
        start(Engine.defaultConfig(), SourceCaptureObserver.NONE);
        FakeServer server = new FakeServer(TestWorld.create(engine, "Leaving"));
        open(server);

        stop(server, true);

        assertEquals("screen.worldarchive.notice.exit_done", reports.exitOutcome.get(30, TimeUnit.SECONDS).key());
        awaitIdle();
        BackupRecord exit = onlyRecord(server.world.id());
        assertEquals(BackupTrigger.WORLD_EXIT, exit.manifest().trigger());
        TestWorld.assertSameFiles(server.world.files(), restore(exit.manifest().backupId()));
    }

    @Test
    void aStopWithoutTheFinalSaveMakesNoBackupAndSaysTheWorldWasNotSaved() throws Exception {
        start(Engine.defaultConfig(), SourceCaptureObserver.NONE);
        FakeServer server = new FakeServer(TestWorld.create(engine, "Crashed"));
        open(server);

        stop(server, false);

        assertEquals("screen.worldarchive.notice.save_missing", reports.notMade.get(30, TimeUnit.SECONDS).key());
        assertTrue(engine.records(server.world.id()).isEmpty());
        assertEquals(0, reports.started.size());
    }

    @Test
    void quittingWhileABackupCopiesTheWorldStillBacksUpItsFinalState() throws Exception {
        start(Engine.defaultConfig(), holdFirstCapture());
        FakeServer server = new FakeServer(TestWorld.create(engine, "Quitting"));
        BackupWorldContext world = open(server);
        CompletableFuture<BackupResult> manual = backUp(world);
        server.runTasks();
        assertTrue(copying.await(30, TimeUnit.SECONDS));

        stop(server, true);
        release.countDown();

        assertEquals(BackupStatus.SUCCESS, await(manual).status());
        assertEquals("screen.worldarchive.notice.exit_done", reports.exitOutcome.get(30, TimeUnit.SECONDS).key());
        awaitIdle();
        BackupRecord exit = engine.records(server.world.id()).stream()
                .filter(record -> record.manifest().trigger() == BackupTrigger.WORLD_EXIT)
                .findFirst()
                .orElseThrow();
        TestWorld.assertSameFiles(server.world.files(), restore(exit.manifest().backupId()));
    }

    /**
     * The player opens the world again while its world-exit backup still copies it. The new server
     * waits before it loads the world, so its first save never reaches the exit backup.
     */
    @Test
    void reopeningAWorldWaitsUntilItsExitBackupHasCopiedIt() throws Exception {
        start(Engine.defaultConfig(), holdFirstCapture());
        FakeServer server = new FakeServer(TestWorld.create(engine, "Reopened"));
        open(server);
        stop(server, true);
        assertTrue(copying.await(30, TimeUnit.SECONDS));
        Map<String, byte[]> atExit = server.world.files();

        CompletableFuture<Void> reopened = CompletableFuture.runAsync(() -> {
            live.starting(new FakeServer(server.world));
            try {
                server.world.write("region/r.0.0.mca", bytes(256 * 1_024, 77));
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        });
        assertThrows(TimeoutException.class, () -> reopened.get(300, TimeUnit.MILLISECONDS));
        release.countDown();
        reopened.get(30, TimeUnit.SECONDS);

        assertEquals("screen.worldarchive.notice.exit_done", reports.exitOutcome.get(30, TimeUnit.SECONDS).key());
        awaitIdle();
        TestWorld.assertSameFiles(atExit, restore(onlyRecord(server.world.id()).manifest().backupId()));
    }

    @Test
    void cancellingTheExitBackupLeavesNoBackupAndLetsTheWaitingWorldOpen() throws Exception {
        start(Engine.defaultConfig(), holdFirstCapture());
        FakeServer server = new FakeServer(TestWorld.create(engine, "Cancelled exit"));
        open(server);
        stop(server, true);
        assertTrue(copying.await(30, TimeUnit.SECONDS));
        CompletableFuture<Void> reopened =
                CompletableFuture.runAsync(() -> live.starting(new FakeServer(server.world)));
        assertThrows(TimeoutException.class, () -> reopened.get(300, TimeUnit.MILLISECONDS));

        reports.started.getFirst().run();

        reopened.get(30, TimeUnit.SECONDS);
        assertEquals("screen.worldarchive.notice.exit_cancelled",
                reports.exitOutcome.get(30, TimeUnit.SECONDS).key());
        awaitIdle();
        assertTrue(engine.records(server.world.id()).isEmpty());
        assertNoWorldCopies(engine.storage.resolve("capture-temp"));
    }

    /**
     * The settings bind the world's identity to its old folder. The destination selector refuses
     * the world, which once threw out of the stopping event and skipped the game's final save.
     */
    @Test
    void aWorldTheSettingsPlaceElsewhereClosesNormallyAndItsExitBackupSaysWhy() throws Exception {
        TestWorld moved = TestWorld.create(root.resolve("saves"), "Moved");
        start(Engine.defaultConfig(new WorldConfig(
                        moved.id(), true, root.resolve("saves/Old Name"), Optional.empty(), Optional.empty(),
                        StoragePolicy.defaults())),
                SourceCaptureObserver.NONE);
        FakeServer server = new FakeServer(moved);
        open(server);

        stop(server, true);

        Notice notMade = reports.notMade.get(30, TimeUnit.SECONDS);
        assertEquals("screen.worldarchive.notice.exit_not_made", notMade.key());
        assertTrue(notMade.arguments().getFirst().contains("another folder"), notMade.arguments().toString());
        assertTrue(engine.records(moved.id()).isEmpty());
    }

    /** A server that stopped without reporting it leaves its save behind; the next world must not inherit it. */
    @Test
    void theNextWorldBacksUpAfterAServerThatNeverReportedItsStop() throws Exception {
        start(Engine.defaultConfig(), SourceCaptureObserver.NONE);
        FakeServer vanished = new FakeServer(TestWorld.create(engine, "Vanished"));
        CompletableFuture<BackupResult> stuck = backUp(open(vanished));

        FakeServer next = new FakeServer(TestWorld.create(engine, "Next"));
        BackupWorldContext world = open(next);

        assertThrows(ExecutionException.class, () -> await(stuck));
        CompletableFuture<BackupResult> backup = backUp(world);
        next.runTasks();
        assertEquals(BackupStatus.SUCCESS, await(backup).status());
        awaitIdle();
    }

    @Test
    void aCancelDuringTheCopyLeavesNoBackupAndHandsBackTheWorld() throws Exception {
        start(Engine.defaultConfig(), holdFirstCapture());
        FakeServer server = new FakeServer(TestWorld.create(engine, "Cancelled"));
        CompletableFuture<BackupResult> backup = backUp(open(server));
        server.runTasks();
        assertTrue(copying.await(30, TimeUnit.SECONDS));

        assertTrue(backup.cancel(true));

        assertTrue(backup.isCancelled());
        awaitIdle();
        server.runTasks();
        assertEquals(List.of(false, true), server.autoSaveChanges);
        assertTrue(engine.records(server.world.id()).isEmpty());
        assertNoWorldCopies(engine.storage.resolve("capture-temp"));
    }

    @Test
    void aCancelWhileTheServerSavesKeepsSettingsWaitingUntilTheBackupStopped() throws Exception {
        start(Engine.defaultConfig(), SourceCaptureObserver.NONE);
        FakeServer server = new FakeServer(TestWorld.create(engine, "Saving"));
        CompletableFuture<BackupResult> backup = backUp(open(server));
        List<Boolean> idleAfterCancel = new ArrayList<>();
        server.duringSave = () -> {
            assertTrue(backup.cancel(true));
            idleAfterCancel.add(engine.graph.gate().awaitIdle(Duration.ZERO));
            holdServerThreadWhileWorkersRun(backup, server.world.id());
            return null;
        };

        server.runTasks();
        awaitIdle();
        server.runTasks();

        assertEquals(List.of(false), idleAfterCancel);
        assertTrue(backup.isCancelled());
        assertEquals(List.of(false, true), server.autoSaveChanges);
        assertTrue(engine.records(server.world.id()).isEmpty());
    }

    /**
     * A paused game does not tick, so nothing changed: the schedule skips it without saving or a
     * word. Once the server ticked, the next run backs up, although only the save rewrote level.dat.
     */
    @Test
    void theScheduleSkipsAGameThatDidNotTickSinceTheLastBackup() throws Exception {
        start(Engine.defaultConfig(), SourceCaptureObserver.NONE);
        FakeServer server = new FakeServer(TestWorld.create(engine, "Paused"));
        open(server);

        runSchedule(server);
        assertEquals(1, engine.records(server.world.id()).size());
        runSchedule(server);
        assertEquals(1, server.saves);
        server.ticks += 20;
        runSchedule(server);

        assertEquals(2, engine.records(server.world.id()).size());
        assertEquals(2, server.saves);
        assertEquals(List.of(), reports.warnings);
        assertTrue(server.autoSave);
    }

    @Test
    void theScheduleSkipsAWorldThePlayerTurnedOffWithoutAWarning() throws Exception {
        TestWorld off = TestWorld.create(root.resolve("saves"), "Off");
        start(Engine.defaultConfig(new WorldConfig(
                        off.id(), false, off.path(), Optional.empty(), Optional.empty(), StoragePolicy.defaults())),
                SourceCaptureObserver.NONE);
        FakeServer server = new FakeServer(off);
        open(server);

        server.ticks += 20;
        runSchedule(server);

        assertEquals(0, server.saves);
        assertEquals(List.of(), reports.warnings);
        assertTrue(engine.records(off.id()).isEmpty());
    }

    private void start(WorldArchiveConfig config, SourceCaptureObserver observer) {
        engine = new Engine(root, new Engine.TestClock(Instant.parse("2026-09-01T12:00:00Z")), config, observer);
        resolver = new WorldIdentityResolver(engine.saves, engine.identities, new WorldIdentityResolver.Listener() {
            @Override
            public void found(WorldId worldId, Path worldDirectory) {
            }

            @Override
            public void copyFound(Path copy) {
            }
        });
        resolver.configure(engine.graph.current().orElseThrow().config());
        live = new LiveWorldBackups(engine.graph, resolver, reports, nanos::get);
    }

    private BackupWorldContext open(FakeServer server) throws InterruptedException {
        live.started(server);
        long deadline = System.nanoTime() + Engine.TIMEOUT.toNanos();
        while (live.liveWorld().isEmpty()) {
            assertTrue(System.nanoTime() < deadline, "the open world was never resolved");
            live.tick();
            Thread.sleep(5);
        }
        return live.liveWorld().orElseThrow();
    }

    private void stop(FakeServer server, boolean finalSave) throws IOException {
        live.stopping(server);
        if (finalSave) {
            server.world.write("level.dat", bytes(4_096, 999));
            live.saved(server, true, false);
        }
        live.stopped(server);
    }

    private CompletableFuture<BackupResult> backUp(BackupWorldContext world) {
        CreateBackupRequest request = new CreateBackupRequest(
                world.worldId(), world.worldDirectory(), world.displayName(), Optional.empty(), BackupTrigger.MANUAL);
        return live.backUpOpenWorld(
                engine.graph.current().orElseThrow(), request, ProgressListener.NO_OP, engine.graph.gate().enterWork());
    }

    private void runSchedule(FakeServer server) throws InterruptedException {
        live.tick();
        nanos.addAndGet(SCHEDULE.toNanos());
        live.tick();
        server.runTasks();
        awaitIdle();
        server.runTasks();
    }

    // On a busy computer the server thread can stop before it passes a cancel on, and the workers go on without it.
    private void holdServerThreadWhileWorkersRun(Object backup, WorldId worldId) throws InterruptedException {
        CountDownLatch held = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            synchronized (backup) {
                held.countDown();
                awaitBusy(worldId, true);
                awaitBusy(worldId, false);
            }
        });
        held.await();
    }

    private void awaitBusy(WorldId worldId, boolean busy) {
        long deadline = System.nanoTime() + Engine.TIMEOUT.toNanos();
        while (engine.coordinator.isBusy(worldId) != busy && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    private void awaitIdle() throws InterruptedException {
        assertTrue(engine.graph.gate().awaitIdle(Engine.TIMEOUT), "backup work did not finish");
    }

    private BackupRecord onlyRecord(WorldId worldId) throws IOException {
        List<BackupRecord> records = engine.records(worldId);
        assertEquals(1, records.size(), records.toString());
        return records.getFirst();
    }

    private Path restore(BackupId backupId) throws Exception {
        return await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(backupId, engine.saves, "Restored"), ProgressListener.NO_OP))
                .restoredWorldDirectory();
    }

    /** The game locks the world, then the new server gives up its wait at once and writes the player. */
    private void openAgainWithoutWaiting(FakeServer closed) throws Exception {
        closed.world.write("session.lock", "locked by the next server".getBytes(StandardCharsets.UTF_8));
        Thread opening = Thread.ofVirtual().unstarted(() -> {
            Thread.currentThread().interrupt();
            live.starting(new FakeServer(closed.world));
        });
        opening.start();
        opening.join();
        closed.writePlayer(999);
    }

    private SourceCaptureObserver holdThePlayerFile() {
        return beforeCopyOf(PLAYER, () -> {
            copying.countDown();
            release.await();
        });
    }

    private SourceCaptureObserver holdFirstCapture() {
        AtomicBoolean first = new AtomicBoolean(true);
        return new SourceCaptureObserver() {
            @Override
            public void beforeFileCopy(Path relativePath) throws InterruptedException {
                if (first.compareAndSet(true, false)) {
                    copying.countDown();
                    release.await();
                }
            }
        };
    }

    /** The backup in {@code waiting} saw a write after its save, and the server did not make the next save yet. */
    private FakeServer waitingForANewSave(String name) throws Exception {
        FakeServer server = aServerThatPausesOnce(name);
        waiting = backUp(open(server));
        // Only the first save: the copy may ask for the next one while this task still runs.
        server.tasks.remove().run();
        long deadline = System.nanoTime() + Engine.TIMEOUT.toNanos();
        while (server.tasks.isEmpty()) {
            assertTrue(System.nanoTime() < deadline, "the copy never asked for a new save");
            Thread.sleep(1);
        }
        return server;
    }

    /** The game writes the player file after the first save of a backup, right before that file is copied. */
    private FakeServer aServerThatPausesOnce(String name) throws IOException {
        AtomicReference<FakeServer> game = new AtomicReference<>();
        AtomicBoolean paused = new AtomicBoolean();
        start(Engine.defaultConfig(), beforeCopyOf(PLAYER, () -> {
            if (paused.compareAndSet(false, true)) {
                game.get().writePlayer(999);
            }
        }));
        game.set(new FakeServer(TestWorld.create(engine, name)));
        return game.get();
    }

    private static SourceCaptureObserver beforeCopyOf(String file, Action action) {
        return new SourceCaptureObserver() {
            @Override
            public void beforeFileCopy(Path relativePath) throws IOException, InterruptedException {
                if (relativePath.equals(Path.of(file))) {
                    action.run();
                }
            }
        };
    }

    private static void assertNoWorldCopies(Path folder) throws IOException {
        if (!Files.exists(folder)) {
            return;
        }
        try (Stream<Path> files = Files.walk(folder)) {
            List<Path> copies = files.filter(file -> file.getFileName().toString().equals("level.dat")).toList();
            assertFalse(copies.stream().findAny().isPresent(), copies.toString());
        }
    }

    @FunctionalInterface
    private interface Action {
        void run() throws IOException, InterruptedException;
    }

    private static final class FakeServer implements LiveServer {
        private final TestWorld world;
        private final Thread serverThread = Thread.currentThread();
        private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
        private final List<Boolean> autoSaveChanges = new ArrayList<>();
        private volatile boolean autoSave = true;
        private volatile int ticks;
        private volatile Runnable beforeNextWorkerTask;
        private Callable<Void> duringSave = () -> null;
        private boolean coarseTimes;
        private int saves;

        private FakeServer(TestWorld world) {
            this.world = world;
        }

        private void runTasks() {
            for (Runnable task = tasks.poll(); task != null; task = tasks.poll()) {
                task.run();
            }
        }

        private BackupResult runTasksUntilDone(CompletableFuture<BackupResult> backup) throws Exception {
            long deadline = System.nanoTime() + Engine.TIMEOUT.toNanos();
            while (!backup.isDone() && System.nanoTime() < deadline) {
                runTasks();
                Thread.sleep(1);
            }
            return await(backup);
        }

        /** The player's items live partly here and partly in chests, which the region file holds. */
        private void writePlayer(int seed) throws IOException {
            write(PLAYER, bytes(PLAYER_BYTES, seed));
        }

        private void write(String file, byte[] contents) throws IOException {
            world.write(file, contents);
            if (coarseTimes) {
                for (String written : world.files().keySet()) {
                    Path path = world.path().resolve(written);
                    Files.setLastModifiedTime(path,
                            FileTime.fromMillis(Files.getLastModifiedTime(path).toMillis() / 2_000 * 2_000));
                }
            }
        }

        @Override
        public Path worldDirectory() {
            return world.path();
        }

        @Override
        public String levelName() {
            return world.name();
        }

        @Override
        public void execute(Runnable task) {
            Runnable hook = beforeNextWorkerTask;
            if (hook != null && Thread.currentThread() != serverThread) {
                beforeNextWorkerTask = null;
                hook.run();
            }
            tasks.add(task);
        }

        @Override
        public boolean isServerThread() {
            return Thread.currentThread() == serverThread;
        }

        @Override
        public void saveAll() {
            saves++;
            try {
                duringSave.call();
                write("level.dat", bytes(4_096, 100 + saves));
                write(CHUNKS, bytes(CHUNKS_BYTES, 100 + saves));
                writePlayer(100 + saves);
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        }

        @Override
        public boolean isAutoSave() {
            return autoSave;
        }

        @Override
        public void setAutoSave(boolean enabled) {
            autoSave = enabled;
            autoSaveChanges.add(enabled);
        }

        @Override
        public int tickCount() {
            return ticks;
        }
    }

    private static final class Reports implements BackgroundReports {
        private final List<Runnable> started = new CopyOnWriteArrayList<>();
        private final CompletableFuture<Notice> exitOutcome = new CompletableFuture<>();
        private final CompletableFuture<Notice> notMade = new CompletableFuture<>();
        private final List<Notice> warnings = new CopyOnWriteArrayList<>();
        private volatile Action whenExitStarts = () -> { };

        @Override
        public ExitReport exitStarted(Runnable cancel) {
            started.add(cancel);
            try {
                whenExitStarts.run();
            } catch (IOException | InterruptedException exception) {
                throw new IllegalStateException(exception);
            }
            return new ExitReport() {
                @Override
                public void onProgress(OperationProgress progress) {
                }

                @Override
                public void finished(Notice notice) {
                    exitOutcome.complete(notice);
                }
            };
        }

        @Override
        public void exitNotMade(Notice notice) {
            notMade.complete(notice);
        }

        @Override
        public void scheduledWarning(Notice notice) {
            warnings.add(notice);
        }
    }
}
