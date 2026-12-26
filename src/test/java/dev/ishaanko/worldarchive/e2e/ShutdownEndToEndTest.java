package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.runtime.ConfigurationGate;
import dev.ishaanko.worldarchive.support.LockedFile;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ShutdownEndToEndTest {
    private static final long STOP_MILLIS = 300;
    private static final Duration IDLE = Duration.ofSeconds(10);
    private static final Duration NOT_IDLE = Duration.ofMillis(500);

    @TempDir
    Path root;

    private final CountDownLatch copying = new CountDownLatch(1);
    private Engine engine;

    @AfterEach
    void closeEngine() throws Exception {
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    void quitStopsARunningBackupAndWaitsForItsCleanup() throws Exception {
        engine = start(Engine.onlyDestination(DestinationType.ZIP), holdCopyUntilInterrupted());
        TestWorld world = TestWorld.create(engine, "Quit World");
        CompletableFuture<BackupResult> backup = engine.backup(world, BackupTrigger.WORLD_EXIT, Optional.empty())
                .toCompletableFuture();
        assertTrue(copying.await(Engine.TIMEOUT.toSeconds(), TimeUnit.SECONDS));

        assertTrue(engine.graph.shutdown(false, Duration.ofSeconds(10)));

        assertTrue(backup.isCompletedExceptionally());
        // The world copy is gone. The empty record is what lets the next start say that no backup was made.
        List<Path> left = leftovers(engine.storage);
        assertEquals(1, left.size(), left.toString());
        assertTrue(left.getFirst().toString().endsWith(".exit-0"), left.toString());
        assertEquals(0, Files.size(left.getFirst()));
        assertTrue(engine.records(world.id()).isEmpty());
    }

    /** Holding the world's repository lock keeps the scan open: it cannot read the manifest of the unlisted backup. */
    @ParameterizedTest
    @EnumSource
    void quitStopsTheStartScanAndTheNextStartFinishesIt(BackupList list) throws Exception {
        WorldArchiveConfig config = Engine.onlyDestination(DestinationType.GIT);
        engine = start(config, SourceCaptureObserver.NONE);
        TestWorld world = TestWorld.create(engine, "Unlisted");
        List<BackupId> made = new ArrayList<>();
        for (int backup = 0; backup < 3; backup++) {
            made.add(engine.backupNow(world, BackupTrigger.MANUAL).backupId());
        }
        engine.close();
        List<BackupId> kept = switch (list) {
            case MISSING -> {
                Files.delete(engine.catalogFile());
                yield List.of();
            }
            case UNREADABLE -> {
                Files.writeString(engine.catalogFile(), "not-json");
                yield List.of();
            }
            case DAMAGED_IN_ONE_RECORD -> {
                JsonObject json = JsonParser.parseString(Files.readString(engine.catalogFile())).getAsJsonObject();
                JsonObject last = json.getAsJsonArray("records").get(2).getAsJsonObject().getAsJsonObject("result");
                String damaged = last.get("backupId").getAsString();
                last.getAsJsonArray("destinations").get(0).getAsJsonObject().addProperty("syncStatus", "HALF");
                Files.writeString(engine.catalogFile(), json.toString());
                yield made.stream().filter(backupId -> !backupId.toString().equals(damaged)).toList();
            }
        };
        FileBackupDeletionRegistry deletions =
                new FileBackupDeletionRegistry(engine.storage.resolve("deleted-backups.txt"));
        BackupId gone = BackupId.create();
        deletions.mark(List.of(gone));

        engine = start(config, SourceCaptureObserver.NONE);
        try (FileChannel repository = lockRepository(world); FileLock _ = repository.lock()) {
            CompletionStage<Void> primed = prime();
            assertFalse(idleWithin(Duration.ZERO));
            assertThrows(IllegalStateException.class, () -> engine.graph.admitSettingsChange(otherZipFolder(config)));

            // A repair of the list holds this lock, and an interrupt could lose the list it is about to write.
            assertFalse(new LockedFile(engine.catalogFile()).withLock(() -> {
                engine.graph.stopStartWork();
                return idleWithin(NOT_IDLE);
            }));

            assertTrue(idleWithin(IDLE));
            assertTrue(engine.graph.shutdown(true, Engine.TIMEOUT));
            await(primed);
        }
        assertEquals(Set.copyOf(kept), listed(world));
        assertEquals(Set.of(gone), deletions.marked());

        engine = start(config, SourceCaptureObserver.NONE);
        await(prime());

        assertEquals(Set.copyOf(made), listed(world));
        assertEquals(Set.of(), deletions.marked());
    }

    private enum BackupList { MISSING, UNREADABLE, DAMAGED_IN_ONE_RECORD }

    private Set<BackupId> listed(TestWorld world) throws IOException {
        return engine.records(world.id()).stream()
                .map(record -> record.manifest().backupId())
                .collect(Collectors.toSet());
    }

    @Test
    void quitThatStopsTheStartScanStillWaitsForABackup() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        engine = start(Engine.onlyDestination(DestinationType.GIT), new SourceCaptureObserver() {
            @Override
            public void beforeFileCopy(Path relativePath) throws IOException {
                if (!relativePath.toString().equals("held.dat")) {
                    return;
                }
                copying.countDown();
                try {
                    release.await();
                } catch (InterruptedException interrupted) {
                    throw new InterruptedIOException("The copy was stopped");
                }
            }
        });
        TestWorld world = TestWorld.create(engine, "Still Copying");
        engine.backupNow(world, BackupTrigger.MANUAL);
        Files.delete(engine.catalogFile());
        world.write("held.dat", TestWorld.bytes(64, 1));
        ConfigurationGate.Permit permit = engine.graph.gate().enterWork();
        CompletableFuture<BackupResult> backup = engine.backup(world, BackupTrigger.WORLD_EXIT, Optional.empty())
                .toCompletableFuture();
        engine.graph.current().orElseThrow().releaseWhenIdle(permit, world.id());
        assertTrue(copying.await(Engine.TIMEOUT.toSeconds(), TimeUnit.SECONDS));

        try (FileChannel repository = lockRepository(world); FileLock _ = repository.lock()) {
            CompletionStage<Void> primed = prime();
            engine.graph.stopStartWork();
            await(primed);
            assertFalse(idleWithin(Duration.ZERO));
        }
        release.countDown();

        assertTrue(idleWithin(Engine.TIMEOUT));
        assertEquals(BackupStatus.SUCCESS, await(backup).status());
        assertEquals(List.of(backup.join().backupId()),
                engine.records(world.id()).stream().map(record -> record.manifest().backupId()).toList());
    }

    @Test
    void theCrashCleanupUsesNoWorkerThatAQuitWaitsFor() throws Exception {
        engine = start(Engine.defaultConfig(), SourceCaptureObserver.NONE);
        String crashed = UUID.randomUUID().toString();
        Path captures = Files.createDirectories(engine.storage.resolve("capture-temp"));
        Files.writeString(Files.createDirectory(captures.resolve(crashed)).resolve("level.dat"), "copy");
        Files.createFile(captures.resolve(crashed + ".lock"));
        assertTrue(engine.graph.shutdown(true, Engine.TIMEOUT));

        await(engine.graph.removeAbandonedCaptures());

        assertFalse(Files.exists(captures.resolve(crashed)));
        assertFalse(Files.exists(captures.resolve(crashed + ".lock")));
    }

    private Engine start(WorldArchiveConfig config, SourceCaptureObserver observer) {
        return new Engine(root, new Engine.TestClock(Instant.parse("2026-09-01T12:00:00Z")), config, observer);
    }

    private boolean idleWithin(Duration time) throws IOException {
        try {
            return engine.graph.gate().awaitIdle(time);
        } catch (InterruptedException interrupted) {
            throw new InterruptedIOException("The wait was stopped");
        }
    }

    private CompletionStage<Void> prime() {
        return engine.graph.prime(Optional.empty(), engine.graph.current().orElseThrow());
    }

    private FileChannel lockRepository(TestWorld world) throws IOException {
        Path repository = engine.git.repositoryFor(world.id());
        return FileChannel.open(repository.resolveSibling(repository.getFileName() + ".worldarchive.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    private WorldArchiveConfig otherZipFolder(WorldArchiveConfig config) {
        return config.withZip(config.zip().withDestination(Optional.of(root.resolve("elsewhere"))));
    }

    private SourceCaptureObserver holdCopyUntilInterrupted() {
        return new SourceCaptureObserver() {
            @Override
            public void beforeFileCopy(Path relativePath) throws IOException {
                if (!relativePath.toString().equals("level.dat")) {
                    return;
                }
                copying.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException interrupted) {
                    long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_MILLIS);
                    while (System.nanoTime() < end) {
                        Thread.onSpinWait();
                    }
                    throw new InterruptedIOException("The copy was stopped");
                }
            }
        };
    }

    private static List<Path> leftovers(Path storage) throws IOException {
        try (Stream<Path> files = Files.walk(storage)) {
            return files.filter(Files::isRegularFile)
                    .filter(file -> file.startsWith(storage.resolve("capture-temp"))
                            ? !file.getFileName().toString().endsWith(".lock")
                            : file.getFileName().toString().endsWith(".partial"))
                    .toList();
        }
    }
}
