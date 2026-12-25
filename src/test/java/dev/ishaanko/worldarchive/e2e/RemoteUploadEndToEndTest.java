package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.GitCli.bareRepository;
import static dev.ishaanko.worldarchive.e2e.GitCli.git;
import static dev.ishaanko.worldarchive.e2e.GitCli.gitCopy;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteBranches;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteConfig;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteMain;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.TestWorld.bytes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.ui.model.BackupOutcomeSummary;
import dev.ishaanko.worldarchive.ui.model.BackupRow;
import dev.ishaanko.worldarchive.ui.model.BackupText;
import dev.ishaanko.worldarchive.ui.model.SyncBatch;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Upload to remote setting through the real engine, with a local bare repository as the remote. */
class RemoteUploadEndToEndTest {
    @TempDir
    Path root;

    private Engine engine;

    @AfterEach
    void closeEngine() throws Exception {
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    void onceADayUploadsTheFirstBackupOfEachDayAndSyncUploadsTheRest() throws Exception {
        Path remote = bareRepository(root.resolve("daily.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Daily");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONCE_A_DAY));

        BackupResult morning = backup(world, 1);
        engine.clock.advance(Duration.ofHours(3));
        BackupResult afternoon = backup(world, 2);

        assertEquals(SyncStatus.SYNCED, gitCopy(morning).syncStatus());
        assertEquals(BackupStatus.SUCCESS, afternoon.status(), "a backup kept here is not a problem");
        assertEquals(DestinationStatus.SUCCESS, gitCopy(afternoon).status());
        assertEquals(Optional.empty(), gitCopy(afternoon).message());
        assertEquals(SyncStatus.NOT_SYNCED, listed(afternoon.backupId()).syncStatus());
        assertEquals(List.of(morning.backupId()), List.copyOf(remoteBranches(remote).keySet()));

        BackupResult synced = await(engine.recovery.syncBackup(afternoon.backupId(), ProgressListener.NO_OP));

        assertEquals(SyncStatus.SYNCED, gitCopy(synced).syncStatus());
        assertEquals(SyncStatus.SYNCED, listed(afternoon.backupId()).syncStatus());
        assertEquals(List.of(morning.backupId(), afternoon.backupId()), List.copyOf(remoteBranches(remote).keySet()));

        engine.clock.advance(Duration.ofDays(1));
        BackupResult nextDay = backup(world, 3);

        assertEquals(SyncStatus.SYNCED, gitCopy(nextDay).syncStatus());
        assertEquals(List.of(morning.backupId(), afternoon.backupId(), nextDay.backupId()), List.copyOf(remoteBranches(remote).keySet()));
    }

    /** A newer backup that stayed here must not keep the remote's main behind the backups it has. */
    @Test
    void syncMovesMainToTheNewestBackupTheRemoteHolds() throws Exception {
        Path remote = bareRepository(root.resolve("main.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Main");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        BackupResult older = backup(world, 1);
        engine.clock.advance(Duration.ofHours(1));
        BackupResult newer = backup(world, 2);

        await(engine.recovery.syncBackup(older.backupId(), ProgressListener.NO_OP));
        assertEquals(remoteBranches(remote).get(older.backupId()), remoteMain(remote));

        await(engine.recovery.syncBackup(newer.backupId(), ProgressListener.NO_OP));
        await(engine.recovery.syncBackup(older.backupId(), ProgressListener.NO_OP));
        assertEquals(remoteBranches(remote).get(newer.backupId()), remoteMain(remote));
    }

    @Test
    void syncingSeveralBackupsUploadsThemOldestFirstInOneOperation() throws Exception {
        Path remote = bareRepository(root.resolve("batch.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Batch");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = threeBackups(world);
        SyncBatch batch = selected(made.get(2), made.get(0), made.get(1));

        List<BackupResult> results = await(engine.recovery.syncBackups(
                world.id(), batch.backupIds(), ProgressListener.NO_OP));

        assertEquals(made, batch.backupIds());
        assertEquals(made, results.stream().map(BackupResult::backupId).toList());
        assertEquals(3, batch.summarize(results).uploaded());
        for (BackupId backupId : made) {
            assertEquals(SyncStatus.SYNCED, listed(backupId).syncStatus());
        }
        assertEquals(made, List.copyOf(remoteBranches(remote).keySet()));
        assertEquals(remoteBranches(remote).get(made.get(2)), remoteMain(remote));
    }

    /** The remote is away only while the middle backup uploads; the batch goes on without it. */
    @Test
    void aFailedUploadIsNamedAndTheRestOfTheBatchStillUploads() throws Exception {
        Path remote = bareRepository(root.resolve("flaky.git"));
        Path away = root.resolve("flaky-away.git");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Flaky");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = threeBackups(world);
        SyncBatch batch = selected(made.toArray(BackupId[]::new));
        ProgressListener unplugMiddle = update -> {
            if (update.phase() != OperationPhase.PREPARING) {
                return;
            }
            try {
                if (update.backupId().equals(Optional.of(made.get(1)))) {
                    Files.move(remote, away);
                } else if (update.backupId().equals(Optional.of(made.get(2)))) {
                    Files.move(away, remote);
                }
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        };

        List<BackupResult> results = await(engine.recovery.syncBackups(world.id(), batch.backupIds(), unplugMiddle));

        SyncBatch.Summary summary = batch.summarize(results);
        assertEquals(BackupStatus.PARTIAL_SUCCESS, summary.status());
        assertEquals(2, summary.uploaded());
        assertEquals(1, summary.failures().size());
        assertEquals(BackupText.name(batch.rows().get(1)), summary.failures().getFirst().name());
        assertTrue(summary.failures().getFirst().reason().isPresent(), summary.toString());
        assertEquals(SyncStatus.SYNCED, listed(made.get(0)).syncStatus());
        assertTrue(listed(made.get(1)).syncStatus() != SyncStatus.SYNCED, listed(made.get(1)).toString());
        assertEquals(SyncStatus.SYNCED, listed(made.get(2)).syncStatus());
        assertEquals(List.of(made.get(0), made.get(2)), List.copyOf(remoteBranches(remote).keySet()));
    }

    @Test
    void cancelKeepsTheUploadsThatFinishedAndStartsNoMore() throws Exception {
        Path remote = bareRepository(root.resolve("cancel.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Cancel");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = threeBackups(world);
        AtomicReference<CompletableFuture<List<BackupResult>>> running = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        ProgressListener cancelAtMiddle = update -> {
            if (update.backupId().equals(Optional.of(made.get(1))) && update.phase() == OperationPhase.PREPARING) {
                awaitQuietly(started);
                running.get().cancel(true);
            }
        };

        running.set(engine.recovery.syncBackups(world.id(), made, cancelAtMiddle).toCompletableFuture());
        started.countDown();

        assertThrows(CancellationException.class, () -> running.get().join());
        assertEquals(SyncStatus.SYNCED, listed(made.get(0)).syncStatus());
        assertEquals(SyncStatus.NOT_SYNCED, listed(made.get(1)).syncStatus());
        assertEquals(SyncStatus.NOT_SYNCED, listed(made.get(2)).syncStatus());
        assertEquals(List.of(made.get(0)), List.copyOf(remoteBranches(remote).keySet()));
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Three backups an hour apart that stayed on this computer, oldest first. */
    private List<BackupId> threeBackups(TestWorld world) throws Exception {
        List<BackupId> made = new ArrayList<>();
        for (int seed = 1; seed <= 3; seed++) {
            BackupId backupId = backup(world, seed).backupId();
            assertEquals(SyncStatus.NOT_SYNCED, listed(backupId).syncStatus());
            made.add(backupId);
            engine.clock.advance(Duration.ofHours(1));
        }
        return made;
    }

    /** The browser's batch for these backups, selected in this order. */
    private SyncBatch selected(BackupId... backupIds) throws Exception {
        List<BackupRow> rows = new ArrayList<>();
        for (BackupId backupId : backupIds) {
            rows.add(BackupRow.from(engine.catalog.find(backupId).orElseThrow()));
        }
        return SyncBatch.of(rows);
    }

    /** A remote that was deleted and created again is empty, whatever the backup list still says. */
    @Test
    void syncUploadsAgainToARemoteThatWasReplaced() throws Exception {
        Path remote = bareRepository(root.resolve("replaced.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Replaced");
        engine = start(remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        BackupResult uploaded = backup(world, 1);
        assertEquals(SyncStatus.SYNCED, listed(uploaded.backupId()).syncStatus());
        try (Stream<Path> files = Files.walk(remote)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
        bareRepository(root.resolve("replaced.git"));

        BackupResult synced = await(engine.recovery.syncBackup(uploaded.backupId(), ProgressListener.NO_OP));

        assertEquals(SyncStatus.SYNCED, gitCopy(synced).syncStatus());
        assertEquals(List.of(uploaded.backupId()), List.copyOf(remoteBranches(remote).keySet()));
    }

    /** Cleanup can leave a backup only on the remote; Sync must neither fail it nor move main behind it. */
    @Test
    void syncLeavesABackupThatIsOnlyOnTheRemoteAsItIs() throws Exception {
        Path remote = bareRepository(root.resolve("remote-only.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "RemoteOnly");
        engine = start(remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        BackupResult older = backup(world, 1);
        engine.clock.advance(Duration.ofHours(1));
        BackupResult newer = backup(world, 2);
        String newest = remoteBranches(remote).get(newer.backupId());
        assertTrue(await(engine.git.deleteLocalSnapshot(world.id(), newer.backupId())));

        BackupResult remoteOnly = await(engine.recovery.syncBackup(newer.backupId(), ProgressListener.NO_OP));
        await(engine.recovery.syncBackup(older.backupId(), ProgressListener.NO_OP));

        assertEquals(SyncStatus.SYNCED, gitCopy(remoteOnly).syncStatus());
        assertEquals(DestinationStatus.SUCCESS, listed(newer.backupId()).status());
        assertEquals(SyncStatus.SYNCED, listed(newer.backupId()).syncStatus());
        assertEquals(newest, remoteMain(remote));
    }

    /** The world moved to a new remote: its imported backup and its remote-only backup cannot be sent there. */
    @Test
    void syncDoesNotCountBackupsItNeverSentAsUploaded() throws Exception {
        Path oldRemote = bareRepository(root.resolve("old.git"));
        Path newRemote = bareRepository(root.resolve("new.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Moved");
        engine = new Engine(root.resolve("laptop"), new Engine.TestClock(Instant.parse("2026-08-01T08:00:00Z")),
                remoteConfig(world, oldRemote, RemoteUpload.EVERY_BACKUP), SourceCaptureObserver.NONE);
        BackupId imported = backup(world, 1).backupId();
        engine.close();
        engine = start(remoteConfig(world, oldRemote, RemoteUpload.EVERY_BACKUP));
        engine.importAll(await(engine.imports.previewGit(oldRemote.toString())));
        BackupId remoteOnly = backup(world, 2).backupId();
        assertTrue(await(engine.git.deleteLocalSnapshot(world.id(), remoteOnly)));
        engine.close();
        engine = start(remoteConfig(world, newRemote, RemoteUpload.ONLY_WITH_SYNC));
        BackupId local = backup(world, 3).backupId();
        List<DestinationResult> before = List.of(listed(imported), listed(remoteOnly));
        SyncBatch batch = selected(imported, remoteOnly, local);

        List<BackupResult> results = await(engine.recovery.syncBackups(
                world.id(), batch.backupIds(), ProgressListener.NO_OP));

        SyncBatch.Summary summary = batch.summarize(results);
        assertEquals(List.of(local), List.copyOf(remoteBranches(newRemote).keySet()));
        assertEquals(1, summary.uploaded(), summary.toString());
        assertEquals(2, summary.notSent(), summary.toString());
        assertEquals(BackupStatus.PARTIAL_SUCCESS, summary.status());
        assertEquals(before, List.of(listed(imported), listed(remoteOnly)), "the backup list keeps their state");
        for (BackupId notSent : List.of(imported, remoteOnly)) {
            BackupOutcomeSummary single = BackupOutcomeSummary.from(BackupOperation.SYNC,
                    await(engine.recovery.syncBackup(notSent, ProgressListener.NO_OP)));
            assertEquals(BackupStatus.SKIPPED, single.status(), single.toString());
            assertEquals("Backup not sent to the remote", single.headline());
            assertEquals(1, single.lines().size(), single.toString());
        }
    }

    /** For example a Git folder on an unplugged drive. */
    @Test
    void aBackupThatNeverUploadedAndIsNotFoundHereIsAFailedSync() throws Exception {
        Path remote = bareRepository(root.resolve("unplugged.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Unplugged");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        BackupId backupId = backup(world, 1).backupId();
        SyncBatch batch = selected(backupId);
        assertTrue(await(engine.git.deleteLocalSnapshot(world.id(), backupId)));

        SyncBatch.Summary summary = batch.summarize(await(engine.recovery.syncBackups(
                world.id(), batch.backupIds(), ProgressListener.NO_OP)));

        assertEquals(BackupStatus.FAILED, summary.status(), summary.toString());
        assertEquals(BackupText.name(batch.rows().getFirst()), summary.failures().getFirst().name());
    }

    @Test
    void aRebuiltBackupListShowsACopyTheRemoteLacksAsNotSynced() throws Exception {
        Path remote = bareRepository(root.resolve("rebuilt.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Rebuilt");
        WorldArchiveConfig config = remoteConfig(world, remote, RemoteUpload.ONCE_A_DAY);
        engine = start(config);
        BackupResult uploaded = backup(world, 1);
        BackupResult local = backup(world, 2);
        engine.close();
        Files.writeString(engine.catalogFile(), "not-json");

        engine = start(config);
        await(engine.imports.rebuildLocal());

        assertEquals(SyncStatus.SYNCED, listed(uploaded.backupId()).syncStatus());
        assertEquals(SyncStatus.NOT_SYNCED, listed(local.backupId()).syncStatus());
    }

    @Test
    void deletingABackupThatNeverUploadedLeavesTheRemoteAsItWas() throws Exception {
        Path remote = bareRepository(root.resolve("kept.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Kept");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONCE_A_DAY));
        BackupResult uploaded = backup(world, 1);
        BackupResult local = backup(world, 2);
        String remoteRefs = git(remote, "for-each-ref");

        BackupResult deleted = engine.delete(local.backupId(), ProgressListener.NO_OP);

        assertEquals(BackupStatus.SUCCESS, deleted.status(), deleted.destinations().toString());
        assertEquals(List.of(uploaded.backupId()), engine.records(world.id()).stream()
                .map(record -> record.manifest().backupId())
                .toList());
        assertEquals(remoteRefs, git(remote, "for-each-ref"));
    }

    private BackupResult backup(TestWorld world, int seed) throws Exception {
        world.write("region/r.0.0.mca", bytes(256 * 1_024, 100 + seed));
        return engine.backupNow(world, BackupTrigger.MANUAL);
    }

    private DestinationResult listed(BackupId backupId) throws Exception {
        return gitCopy(engine.catalog.find(backupId).orElseThrow().result());
    }

    private Engine start(WorldArchiveConfig config) {
        return new Engine(root, new Engine.TestClock(Instant.parse("2026-09-01T08:00:00Z")), config,
                SourceCaptureObserver.NONE);
    }
}
