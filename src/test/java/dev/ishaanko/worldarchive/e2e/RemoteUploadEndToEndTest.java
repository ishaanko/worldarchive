package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.GitCli.bareRepository;
import static dev.ishaanko.worldarchive.e2e.GitCli.git;
import static dev.ishaanko.worldarchive.e2e.GitCli.gitCopy;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteBranches;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteConfig;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteMain;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.TestWorld.bytes;
import static dev.ishaanko.worldarchive.e2e.TestWorld.deleteTree;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.LockingWorldOperationGate;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.recovery.BackupRecoveryService;
import dev.ishaanko.worldarchive.storage.git.GitBackendSettings;
import dev.ishaanko.worldarchive.storage.git.GitCommandTimeoutException;
import dev.ishaanko.worldarchive.storage.git.LfsTestServer;
import dev.ishaanko.worldarchive.storage.git.RegionFileBuilder;
import dev.ishaanko.worldarchive.storage.git.SystemGitCommandRunner;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.ui.model.BackupOutcomeSummary;
import dev.ishaanko.worldarchive.ui.model.BackupRow;
import dev.ishaanko.worldarchive.ui.model.BackupText;
import dev.ishaanko.worldarchive.ui.model.DeleteBatchSummary;
import dev.ishaanko.worldarchive.ui.model.SyncBatch;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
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

    @Test
    void aSyncThatSendsNoBackupLeavesTheDaysUploadToTheNextBackup() throws Exception {
        Path remote = bareRepository(root.resolve("unused.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Unused");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONCE_A_DAY));
        List<BackupId> uploaded = new ArrayList<>();
        for (int day = 1; day <= 4; day++) {
            BackupResult first = backup(world, day);
            assertEquals(SyncStatus.SYNCED, gitCopy(first).syncStatus(), "day " + day);
            uploaded.add(first.backupId());
            engine.clock.advance(Duration.ofDays(1));
            // One backup goes alone, several go as a group.
            await(engine.recovery.syncBackups(world.id(), uploaded, ProgressListener.NO_OP));
        }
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
        List<BackupId> made = backups(world, 3);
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

    @Test
    void aRefusedUploadIsNamedAndTheRestOfTheBatchStillUploads() throws Exception {
        Path remote = bareRepository(root.resolve("picky.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Picky");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = backups(world, 3);
        SyncBatch batch = selected(made.toArray(BackupId[]::new));
        hook(remote, "update", "case $1 in *" + made.get(1) + ") echo not this one >&2; exit 1;; esac");

        List<BackupResult> results = await(engine.recovery.syncBackups(
                world.id(), batch.backupIds(), ProgressListener.NO_OP));

        SyncBatch.Summary summary = batch.summarize(results);
        assertEquals(BackupStatus.PARTIAL_SUCCESS, summary.status());
        assertEquals(2, summary.uploaded());
        assertEquals(1, summary.failures().size());
        assertEquals(BackupText.name(batch.rows().get(1)), summary.failures().getFirst().name());
        assertTrue(summary.failures().getFirst().reason().isPresent(), summary.toString());
        assertEquals(SyncStatus.SYNCED, listed(made.get(0)).syncStatus());
        assertEquals(SyncStatus.PENDING, listed(made.get(1)).syncStatus());
        assertEquals(SyncStatus.SYNCED, listed(made.get(2)).syncStatus());
        assertEquals(List.of(made.get(0), made.get(2)), List.copyOf(remoteBranches(remote).keySet()));
        assertEquals(remoteBranches(remote).get(made.get(2)), remoteMain(remote));
    }

    /** The point of a group: what its backups share is asked about once, and they arrive in one push. */
    @Test
    void waitingBackupsNameEachObjectOnceAndArriveInOnePush() throws Exception {
        Path remote = bareRepository(root.resolve("grouped.git"));
        Path pushes = root.resolve("pushes");
        hook(remote, "post-receive", "cat >> '" + pushes + "'; echo end >> '" + pushes + "'");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Grouped");
        for (int region = 1; region <= 30; region++) {
            world.write("region/r." + region + ".9.mca", bytes(300, 1_000 + region));
        }
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = backups(world, 5);
        try (LfsTestServer server = new LfsTestServer()) {
            git(engine.git.repositoryFor(world.id()), "config", "lfs.url", server.url());

            await(engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP));

            assertEquals(storedHere(world), server.stored);
            assertEquals(server.stored.size(), server.named.size(), "each object was named once");
        }
        List<String> pushed = Files.readAllLines(pushes);
        assertEquals(1, pushed.stream().filter("end"::equals).count());
        assertEquals(1, pushed.stream().filter(line -> line.endsWith("refs/heads/main")).count());
        assertEquals(made, List.copyOf(remoteBranches(remote).keySet()));
        assertEquals(remoteBranches(remote).get(made.getLast()), remoteMain(remote));
        for (BackupId backupId : made) {
            assertEquals(SyncStatus.SYNCED, listed(backupId).syncStatus());
        }
    }

    /** Git LFS 3.7 reports success for this refusal, so a group must not take it as one: the next push heals it. */
    @Test
    void anObjectOfAllBackupsThatIsRefusedOnceIsSentAgainInTheSameSync() throws Exception {
        Path remote = bareRepository(root.resolve("refusing.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Refusing");
        byte[] shared = bytes(300, 1_000);
        world.write("region/r.1.9.mca", shared);
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = backups(world, 3);
        try (LfsTestServer server = new LfsTestServer()) {
            git(engine.git.repositoryFor(world.id()), "config", "lfs.url", server.url());
            server.refuse(GitCli.lfsObject(root, shared).getFileName().toString(), 1);

            await(engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP));

            assertEquals(storedHere(world), server.stored);
        }
        assertEquals(made, List.copyOf(remoteBranches(remote).keySet()));
    }

    /** A shared upload in any order would spend the space on parts of every backup, and none would be complete. */
    @Test
    void aRemoteThatRunsFullHoldsTheOldestBackupsWhole() throws Exception {
        Path remote = bareRepository(root.resolve("full.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Full");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = new ArrayList<>();
        int room = 0;
        for (int seed = 1; seed <= 4; seed++) {
            for (int region = 1; region <= 3; region++) {
                world.write("region/r." + region + ".9.mca", bytes(300, seed * 10 + region));
            }
            made.add(backup(world, seed).backupId());
            engine.clock.advance(Duration.ofHours(1));
            room = seed == 2 ? storedHere(world).size() : room;
        }
        try (LfsTestServer server = new LfsTestServer()) {
            git(engine.git.repositoryFor(world.id()), "config", "lfs.url", server.url());
            git(engine.git.repositoryFor(world.id()), "config", "lfs.transfer.maxretries", "1");
            server.fullAfter(room);

            await(engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP));
        }

        assertEquals(made.subList(0, 2), List.copyOf(remoteBranches(remote).keySet()));
        assertEquals(remoteBranches(remote).get(made.get(1)), remoteMain(remote));
        for (BackupId backupId : made) {
            assertEquals(made.indexOf(backupId) < 2 ? SyncStatus.SYNCED : SyncStatus.PENDING,
                    listed(backupId).syncStatus());
        }
    }

    /** The branches fit in one push only without main, which one backup alone would have moved. */
    @Test
    void aRemoteThatLimitsTheBranchesOfOnePushStillMovesItsMain() throws Exception {
        assertMainMovesUnder("true", "Limited");
    }

    /** No answer about main is not a refusal of it. */
    @Test
    void mainStillMovesWhenTheConnectionDropsDuringItsOwnPush() throws Exception {
        Path once = root.resolve("once");
        assertMainMovesUnder("grep -q refs/heads/backups/ $refs || [ -e '" + once + "' ] || { touch '" + once
                + "'; kill -9 $PPID; }", "Dropped");
    }

    private void assertMainMovesUnder(String script, String name) throws Exception {
        Path remote = bareRepository(root.resolve("limited.git"));
        hook(remote, "pre-receive", "refs='" + root.resolve("refs") + "'; cat > $refs\n"
                + "[ $(wc -l < $refs) -le 3 ] || exit 1\n" + script + "\nexit 0");
        TestWorld world = TestWorld.create(root.resolve("saves"), name);
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = backups(world, 3);

        await(engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP));

        assertEquals(made, List.copyOf(remoteBranches(remote).keySet()));
        assertEquals(remoteBranches(remote).get(made.getLast()), remoteMain(remote));
    }

    /** The damaged backup is left out, so it costs the others neither their upload nor their shared push. */
    @Test
    void aCutShortObjectKeepsOnlyItsOwnBackupBack() throws Exception {
        Path remote = bareRepository(root.resolve("damaged.git"));
        Path pushes = root.resolve("pushes");
        hook(remote, "post-receive", "echo end >> '" + pushes + "'");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Damaged");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = backups(world, 4);
        cutShort(world, 2);

        List<BackupResult> results = await(engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP));

        assertEquals(made, results.stream().map(BackupResult::backupId).toList());
        assertEquals(DestinationStatus.PENDING_SYNC, gitCopy(results.get(1)).status());
        List<BackupId> others = List.of(made.get(0), made.get(2), made.get(3));
        assertEquals(others, List.copyOf(remoteBranches(remote).keySet()));
        for (BackupId backupId : others) {
            assertEquals(SyncStatus.SYNCED, listed(backupId).syncStatus());
        }
        assertEquals(remoteBranches(remote).get(made.getLast()), remoteMain(remote));
        assertEquals(List.of("end"), Files.readAllLines(pushes));
    }

    /** The group ends early so that it does not hold the world's lock for all of the upload. */
    @Test
    void backupsWithMuchNewDataGoInSeveralPushes() throws Exception {
        Path remote = bareRepository(root.resolve("heavy.git"));
        Path pushes = root.resolve("pushes");
        hook(remote, "post-receive", "grep -c refs/heads/backups/ >> '" + pushes + "'");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Heavy");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = new ArrayList<>();
        for (int seed = 0; seed < 4; seed++) {
            world.write("region/r.1.0.mca", bytes(40 * 1_024 * 1_024, seed));
            made.add(engine.backupNow(world, BackupTrigger.MANUAL).backupId());
            engine.clock.advance(Duration.ofHours(1));
        }

        List<BackupResult> results = await(engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP));

        assertEquals(made, results.stream().map(BackupResult::backupId).toList());
        assertTrue(results.stream().allMatch(result -> gitCopy(result).syncStatus() == SyncStatus.SYNCED));
        assertEquals(List.of("2", "2"), Files.readAllLines(pushes));
        assertEquals(made, List.copyOf(remoteBranches(remote).keySet()));
    }

    @Test
    void cancelKeepsTheUploadsThatFinishedAndStartsNoMore() throws Exception {
        Path remote = bareRepository(root.resolve("cancel.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Cancel");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = backups(world, 12);
        AtomicReference<CompletableFuture<List<BackupResult>>> running = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        ProgressListener cancelAtSecondGroup = update -> {
            if (update.backupId().equals(Optional.of(made.get(10))) && update.phase() == OperationPhase.PREPARING) {
                awaitQuietly(started);
                running.get().cancel(true);
            }
        };

        running.set(engine.recovery.syncBackups(world.id(), made, cancelAtSecondGroup).toCompletableFuture());
        started.countDown();

        assertThrows(CancellationException.class, () -> running.get().join());
        for (BackupId backupId : made.subList(0, 10)) {
            assertEquals(SyncStatus.SYNCED, listed(backupId).syncStatus());
        }
        assertEquals(SyncStatus.NOT_SYNCED, listed(made.get(10)).syncStatus());
        assertEquals(SyncStatus.NOT_SYNCED, listed(made.get(11)).syncStatus());
        assertEquals(made.subList(0, 10), List.copyOf(remoteBranches(remote).keySet()));
        assertEquals(remoteBranches(remote).get(made.get(9)), remoteMain(remote));
    }

    @Test
    void cancelWhileAGroupUploadsLeavesTheRemoteWithoutItsBackupsAndSyncCompletesThem() throws Exception {
        Path remote = bareRepository(root.resolve("stopped.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Stopped");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = backups(world, 4);
        try (LfsTestServer server = new LfsTestServer()) {
            git(engine.git.repositoryFor(world.id()), "config", "lfs.url", server.url());
            server.hangAfter(2);
            CompletableFuture<List<BackupResult>> running =
                    engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP).toCompletableFuture();
            while (server.stored.size() < 2 && !running.isDone()) {
                Thread.sleep(20);
            }

            running.cancel(true);

            assertThrows(CancellationException.class, () -> running.get(30, TimeUnit.SECONDS));
            assertEquals("", git(remote, "for-each-ref"));
            for (BackupId backupId : made) {
                assertEquals(SyncStatus.NOT_SYNCED, listed(backupId).syncStatus());
            }
            server.recover();
            await(engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP));
            assertEquals(storedHere(world), server.stored);
        }
        assertEquals(made, List.copyOf(remoteBranches(remote).keySet()));
    }

    /** The time limit is minutes long, so a silent remote must not cost it once per waiting backup. */
    @Test
    void aRemoteThatStopsAnsweringEndsTheWholeSyncAfterAFewWaits() throws Exception {
        Path remote = bareRepository(root.resolve("silent.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Silent");
        engine = start(remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        List<BackupId> made = new ArrayList<>();
        for (int seed = 1; seed <= 12; seed++) {
            made.add(backup(world, seed).backupId());
            engine.clock.advance(Duration.ofHours(1));
        }
        Path waits = root.resolve("waits");
        uploadPack(world, "echo x >> '" + waits + "'; exec sleep 60");

        List<BackupResult> results = impatientSync(world, remote, made);

        assertEquals(made, results.stream().map(BackupResult::backupId).toList());
        for (BackupResult result : results) {
            assertTrue(gitCopy(result).message().orElseThrow().contains("no progress"), result.toString());
            assertEquals(SyncStatus.PENDING, listed(result.backupId()).syncStatus());
        }
        assertEquals(3, Files.readAllLines(waits).size(), "the group and two backups on their own");
    }

    /** Only the large file server is silent, so the backups it took before that still get their branches. */
    @Test
    void aHangPartWayThroughAGroupKeepsTheBackupsBeforeIt() throws Exception {
        Path remote = bareRepository(root.resolve("partway.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Partway");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = backups(world, 2);
        int objects = storedHere(world).size();
        made.addAll(backups(world, 5).subList(2, 5));
        try (LfsTestServer server = new LfsTestServer()) {
            git(engine.git.repositoryFor(world.id()), "config", "lfs.url", server.url());
            server.silentAfter(objects);

            impatientSync(world, remote, made);
        }

        assertEquals(made.subList(0, 2), List.copyOf(remoteBranches(remote).keySet()));
        for (BackupId backupId : made) {
            assertEquals(made.indexOf(backupId) < 2 ? SyncStatus.SYNCED : SyncStatus.PENDING,
                    listed(backupId).syncStatus());
        }
    }

    /** The remote is silent once; two damaged backups after that must not pass for a silent remote. */
    @Test
    void aHangThatPassesStopsNoOtherBackup() throws Exception {
        Path remote = bareRepository(root.resolve("hiccup.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Hiccup");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = backups(world, 5);
        cutShort(world, 1);
        cutShort(world, 2);
        Path once = root.resolve("once");
        uploadPack(world, "[ -e '" + once + "' ] || { touch '" + once + "'; exec sleep 60; }; exec git-upload-pack \"$@\"");

        List<BackupResult> results = impatientSync(world, remote, made);

        assertEquals(made, results.stream().map(BackupResult::backupId).toList());
        assertEquals(made.subList(2, 5), List.copyOf(remoteBranches(remote).keySet()));
        for (BackupResult result : results.subList(2, 5)) {
            assertEquals(SyncStatus.SYNCED, gitCopy(result).syncStatus(), result.toString());
        }
    }

    /** One backup has only a ZIP copy, and two are not here but still say that an earlier upload got no answer. */
    @Test
    void backupsWithoutAGitCopyHereDoNotStopTheOneThatHasIt() throws Exception {
        Path remote = bareRepository(root.resolve("mixed.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Mixed");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC));
        List<BackupId> made = backups(world, 4);
        engine.catalog.update(made.get(0), record -> record.withDestinations(
                List.of(DestinationResult.success(DestinationType.ZIP, "only.zip"))));
        String earlier = new GitCommandTimeoutException(Duration.ofMinutes(5)).getMessage();
        for (BackupId away : made.subList(1, 3)) {
            engine.catalog.update(away, record -> record.withDestinations(List.of(gitCopy(record.result())
                    .withState(DestinationStatus.PENDING_SYNC, Optional.of(earlier), SyncStatus.PENDING))));
            assertTrue(await(engine.git.deleteLocalSnapshot(world.id(), away)));
        }

        List<BackupResult> results = await(engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP));

        assertEquals(made, results.stream().map(BackupResult::backupId).toList());
        assertEquals(SyncStatus.SYNCED, listed(made.get(3)).syncStatus());
        assertEquals(List.of(made.get(3)), List.copyOf(remoteBranches(remote).keySet()));
    }

    /** For example a drive that is away while its mount point is not: Delete must still see that the world's is gone. */
    @Test
    void syncCreatesNoRepositoryInPlaceOfOneThatIsAway() throws Exception {
        Path remote = bareRepository(root.resolve("kept.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Away");
        WorldArchiveConfig config = remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP);
        Path chosen = Files.createDirectories(root.resolve("drive"));
        engine = start(config.withGit(config.git().withRepository(Optional.of(chosen))));
        List<BackupId> made = List.of(backup(world, 1).backupId(), backup(world, 2).backupId());
        Files.move(engine.git.repositoryFor(world.id()), root.resolve("away.git"));

        await(engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP));
        BackupResult deleted = engine.delete(made.getFirst(), ProgressListener.NO_OP);

        assertEquals(DestinationStatus.FAILED, gitCopy(deleted).status());
        assertEquals(Set.copyOf(made), remoteBranches(remote).keySet());
    }

    /** Git runs the command in a shell, which on Windows drops backslashes. */
    private void uploadPack(TestWorld world, String script) throws Exception {
        Path command = Files.writeString(root.resolve("scripted-upload-pack"), "#!/bin/sh\n" + script + "\n");
        assertTrue(command.toFile().setExecutable(true));
        git(engine.git.repositoryFor(world.id()), "config", "remote.origin.uploadpack",
                command.toString().replace('\\', '/'));
    }

    /** Sync through the real recovery service, with a time limit of seconds. */
    private List<BackupResult> impatientSync(TestWorld world, Path remote, List<BackupId> backups) throws Exception {
        GitBackendSettings impatient = new GitBackendSettings(true, engine.git.repositoryRoot(), FolderOrigin.DEFAULT,
                "git", "origin", Optional.empty(), GitDestinationConfig.DEFAULT_LFS_PATTERNS, Duration.ofSeconds(2),
                1_024 * 1_024);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            WorldGitSnapshotStore store = new WorldGitSnapshotStore(
                    impatient, Map.of(world.id(), remote.toString()), new SystemGitCommandRunner(), executor);
            BackupRecoveryService recovery = new BackupRecoveryService(engine.catalog, store, null, null, null,
                    engine.identities, null, executor, new LockingWorldOperationGate(), engine.clock);
            return await(recovery.syncBackups(world.id(), backups, ProgressListener.NO_OP));
        }
    }

    /** Damages the large file that only the backup of this seed holds. */
    private void cutShort(TestWorld world, int seed) throws Exception {
        Path object = GitCli.lfsObject(engine.git.repositoryFor(world.id()), bytes(256 * 1_024, 100 + seed));
        assertTrue(object.toFile().setWritable(true));
        Files.write(object, new byte[] {1});
    }

    private static void hook(Path remote, String name, String script) throws IOException {
        Path hook = Files.createDirectories(remote.resolve("hooks")).resolve(name);
        assertTrue(Files.writeString(hook, "#!/bin/sh\n" + script + "\n").toFile().setExecutable(true));
    }

    private Set<String> storedHere(TestWorld world) throws IOException {
        return lfsObjects(engine.git.repositoryFor(world.id())).stream()
                .map(object -> object.getFileName().toString())
                .collect(Collectors.toSet());
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Backups an hour apart that stayed on this computer, oldest first. */
    private List<BackupId> backups(TestWorld world, int count) throws Exception {
        List<BackupId> made = new ArrayList<>();
        for (int seed = 1; seed <= count; seed++) {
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
        deleteTree(remote);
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
        List<BackupId> local = backups(world, 2);
        List<DestinationResult> before = List.of(listed(imported), listed(remoteOnly));
        SyncBatch batch = selected(imported, remoteOnly, local.get(0), local.get(1));

        List<BackupResult> results = await(engine.recovery.syncBackups(
                world.id(), batch.backupIds(), ProgressListener.NO_OP));

        SyncBatch.Summary summary = batch.summarize(results);
        assertEquals(local, List.copyOf(remoteBranches(newRemote).keySet()));
        assertEquals(2, summary.uploaded(), summary.toString());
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
    void aRebuiltBackupListCallsNoCopySyncedUntilTheNextSync() throws Exception {
        Path remote = bareRepository(root.resolve("rebuilt.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Rebuilt");
        WorldArchiveConfig config = remoteConfig(world, remote, RemoteUpload.ONCE_A_DAY);
        engine = start(config);
        BackupResult uploaded = backup(world, 1);
        engine.clock.advance(Duration.ofMinutes(1));
        BackupResult local = backup(world, 2);
        engine.close();
        Files.writeString(engine.catalogFile(), "not-json");

        engine = start(config);
        await(engine.imports.rebuildLocal());

        List<BackupId> made = List.of(uploaded.backupId(), local.backupId());
        for (BackupId backupId : made) {
            assertEquals(SyncStatus.PENDING, listed(backupId).syncStatus());
        }
        assertEquals(List.of(uploaded.backupId()), List.copyOf(remoteBranches(remote).keySet()));

        await(engine.recovery.syncBackups(world.id(), made, ProgressListener.NO_OP));

        for (BackupId backupId : made) {
            assertEquals(SyncStatus.SYNCED, listed(backupId).syncStatus());
        }
        assertEquals(made, List.copyOf(remoteBranches(remote).keySet()));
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

    /** The remote may be a repository the player already uses; its main is not ours to replace. */
    @Test
    void uploadsLeaveAMainThatHoldsOtherWorkAsItIs() throws Exception {
        Path remote = bareRepository(root.resolve("shared.git"));
        String foreign = commitToMain(remote, "The player's own project\n");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Shared");
        engine = start(remoteConfig(world, remote, RemoteUpload.ONCE_A_DAY));

        BackupResult uploaded = backup(world, 1);
        engine.clock.advance(Duration.ofHours(1));
        BackupResult later = backup(world, 2);
        BackupResult synced = await(engine.recovery.syncBackup(later.backupId(), ProgressListener.NO_OP));

        assertEquals(foreign, remoteMain(remote));
        assertEquals(SyncStatus.SYNCED, gitCopy(uploaded).syncStatus());
        assertEquals(SyncStatus.SYNCED, gitCopy(synced).syncStatus());
        assertEquals(List.of(uploaded.backupId(), later.backupId()), List.copyOf(remoteBranches(remote).keySet()));

        assertEquals(BackupStatus.SUCCESS, engine.delete(later.backupId(), ProgressListener.NO_OP).status());
        assertEquals(foreign, remoteMain(remote));
        assertEquals(List.of(uploaded.backupId()), List.copyOf(remoteBranches(remote).keySet()));
    }

    /** Versions before 0.4.0 ended the placeholder without a line break, and compaction removes the local copy. */
    @Test
    void uploadsReplaceTheMainThatAnEarlierVersionLeftAfterDeletingEverything() throws Exception {
        Path remote = bareRepository(root.resolve("emptied.git"));
        commitToMain(remote, "WorldArchive: all backups were deleted");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Emptied");
        engine = start(remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));

        BackupResult first = backup(world, 1);
        assertEquals(remoteBranches(remote).get(first.backupId()), remoteMain(remote));

        assertEquals(BackupStatus.SUCCESS, engine.delete(first.backupId(), ProgressListener.NO_OP).status());
        engine.clock.advance(Duration.ofHours(1));
        BackupResult second = backup(world, 2);
        assertEquals(remoteBranches(remote).get(second.backupId()), remoteMain(remote));
    }

    /** Someone else can push to main between the look at it and the push; both an upload and a delete must notice. */
    @Test
    void aMainThatChangesAfterItWasReadIsNotReplaced() throws Exception {
        Path remote = bareRepository(root.resolve("raced.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Raced");
        engine = start(remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        backup(world, 1);
        engine.clock.advance(Duration.ofHours(1));
        String shown = remoteMain(remote);
        String foreign = commitToMain(remote, "Pushed by someone else\n");
        changeMainAfterEachListing(world, remote, shown, foreign);

        BackupResult raced = backup(world, 2);

        assertEquals(SyncStatus.SYNCED, gitCopy(raced).syncStatus());
        assertEquals(foreign, remoteMain(remote));

        String commit = remoteBranches(remote).get(raced.backupId());
        changeMainAfterEachListing(world, remote, commit, foreign);
        BackupResult refused = engine.delete(raced.backupId(), ProgressListener.NO_OP);

        assertEquals(DestinationStatus.FAILED, gitCopy(refused).status());
        assertEquals(foreign, remoteMain(remote));
        assertEquals(commit, remoteBranches(remote).get(raced.backupId()));
    }

    /** Every listing shows main at one commit, and main is at the other one as soon as the listing ends. */
    private void changeMainAfterEachListing(TestWorld world, Path remote, String listed, String after)
            throws Exception {
        uploadPack(world, """
                git --git-dir='%1$s' update-ref refs/heads/main %2$s
                git-upload-pack "$@"
                git --git-dir='%1$s' update-ref refs/heads/main %3$s
                """.formatted(remote, listed, after));
    }

    private static String commitToMain(Path remote, String message) throws Exception {
        String tree = git(remote, "mktree").strip();
        String commit = git(remote, message.getBytes(StandardCharsets.UTF_8), Map.of(
                "GIT_AUTHOR_NAME", "WorldArchive", "GIT_AUTHOR_EMAIL", "worldarchive@localhost",
                "GIT_COMMITTER_NAME", "WorldArchive", "GIT_COMMITTER_EMAIL", "worldarchive@localhost"),
                "commit-tree", tree).strip();
        git(remote, "update-ref", "refs/heads/main", commit);
        return commit;
    }

    /** The former remote still holds the backups, so the delete must not read as if every copy were gone. */
    @Test
    void deletingAfterTheRemoteAddressChangedSaysTheFormerRemoteMayKeepItsCopy() throws Exception {
        Path former = bareRepository(root.resolve("former.git"));
        Path current = bareRepository(root.resolve("current.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Moved");
        engine = start(remoteConfig(world, former, RemoteUpload.EVERY_BACKUP));
        BackupId storedHere = backup(world, 1).backupId();
        engine.clock.advance(Duration.ofHours(1));
        BackupId failedToMove = backup(world, 2).backupId();
        engine.clock.advance(Duration.ofHours(1));
        BackupId remoteOnly = backup(world, 3).backupId();
        assertTrue(await(engine.git.deleteLocalSnapshot(world.id(), remoteOnly)));
        engine.close();
        engine = start(remoteConfig(world, current, RemoteUpload.EVERY_BACKUP));
        engine.clock.advance(Duration.ofHours(3));
        BackupId onCurrent = backup(world, 4).backupId();
        Path away = Files.move(current, root.resolve("current-away.git"));
        await(engine.recovery.syncBackup(failedToMove, ProgressListener.NO_OP));
        Files.move(away, current);
        assertEquals(SyncStatus.PENDING, listed(failedToMove).syncStatus());

        for (BackupId backupId : List.of(storedHere, failedToMove, remoteOnly)) {
            BackupRow row = BackupRow.from(engine.catalog.find(backupId).orElseThrow());
            BackupResult deleted = engine.delete(backupId, ProgressListener.NO_OP);
            String shown = DeleteBatchSummary.from(List.of(deleted), List.of(row)).shown().getLast().reason();
            assertTrue(shown.endsWith("that copy is still there."), shown);
        }
        BackupResult everywhere = engine.delete(onCurrent, ProgressListener.NO_OP);

        assertEquals(Optional.empty(), gitCopy(everywhere).message());
        assertEquals(List.of(storedHere, failedToMove, remoteOnly), List.copyOf(remoteBranches(former).keySet()));
        assertEquals(List.of(), List.copyOf(remoteBranches(current).keySet()));
    }

    /** Every upload names every object, whatever an earlier upload reported. */
    @Test
    void aLargeBackupFillsARemoteThatLostObjectsAndANewRemote() throws Exception {
        Path remote = bareRepository(root.resolve("large.git"));
        TestWorld world = largeWorld("Large");
        engine = start(remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        BackupResult first = engine.backupNow(world, BackupTrigger.MANUAL);
        assertEquals(SyncStatus.SYNCED, gitCopy(first).syncStatus());
        assertRemoteHoldsEveryObject(remote, world);

        List<Path> stored = lfsObjects(remote);
        for (int lost = 0; lost < stored.size(); lost += 50) {
            Files.delete(stored.get(lost));
        }
        engine.clock.advance(Duration.ofHours(1));
        BackupResult next = backup(world, 1);

        assertEquals(SyncStatus.SYNCED, gitCopy(next).syncStatus());
        assertRemoteHoldsEveryObject(remote, world);

        engine.close();
        Path other = bareRepository(root.resolve("other.git"));
        engine = start(remoteConfig(world, other, RemoteUpload.EVERY_BACKUP));
        BackupResult synced = await(engine.recovery.syncBackup(next.backupId(), ProgressListener.NO_OP));

        assertEquals(SyncStatus.SYNCED, gitCopy(synced).syncStatus());
        assertEquals(List.of(next.backupId()), List.copyOf(remoteBranches(other).keySet()));
        git(other, "lfs", "fsck", "--objects", remoteMain(other));
        assertTrue(lfsObjects(other).size() > 450, "the snapshot's objects are on the new remote");
    }

    /** One object the remote cannot store is enough to keep the whole backup off its branch list. */
    @Test
    void aLargeBackupIsOnlyOnTheRemoteWhenEveryObjectIs() throws Exception {
        Path remote = bareRepository(root.resolve("partial.git"));
        TestWorld world = largeWorld("Partial");
        engine = start(remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        Path blocked = GitCli.lfsObject(remote, bytes(300, 1_000)).getParent().getParent();
        Files.createDirectories(blocked.getParent());
        Files.writeString(blocked, "a file where the remote needs a folder");

        BackupResult refused = engine.backupNow(world, BackupTrigger.MANUAL);

        assertEquals(DestinationStatus.PENDING_SYNC, gitCopy(refused).status());
        assertTrue(gitCopy(refused).message().orElseThrow().contains(blocked.getFileName() + File.separator),
                gitCopy(refused).toString());
        assertEquals("", git(remote, "for-each-ref"));

        Files.delete(blocked);
        BackupResult synced = await(engine.recovery.syncBackup(refused.backupId(), ProgressListener.NO_OP));

        assertEquals(SyncStatus.SYNCED, gitCopy(synced).syncStatus());
        assertEquals(List.of(refused.backupId()), List.copyOf(remoteBranches(remote).keySet()));
        assertRemoteHoldsEveryObject(remote, world);
    }

    /** Enough objects for several pushes at once: whole files as older versions stored them, and buckets. */
    private TestWorld largeWorld(String name) throws IOException {
        TestWorld world = TestWorld.create(root.resolve("saves"), name);
        for (int region = 0; region < 440; region++) {
            world.write("region/r." + region + ".9.mca", bytes(300, 1_000 + region));
        }
        world.write("region/r.0.5.mca", RegionFileBuilder.scattered(60));
        return world;
    }

    private void assertRemoteHoldsEveryObject(Path remote, TestWorld world) throws IOException {
        Path local = engine.git.repositoryFor(world.id());
        List<Path> objects = lfsObjects(local);
        assertTrue(objects.size() > 450, objects.size() + " objects");
        for (Path object : objects) {
            assertEquals(-1, Files.mismatch(object, remote.resolve(local.relativize(object))), object.toString());
        }
    }

    private static List<Path> lfsObjects(Path repository) throws IOException {
        try (Stream<Path> files = Files.walk(repository.resolve("lfs").resolve("objects"))) {
            return files.filter(Files::isRegularFile).sorted().toList();
        }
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
