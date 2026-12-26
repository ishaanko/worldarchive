package dev.ishaanko.worldarchive.storage.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.core.TestCaptures;
import dev.ishaanko.worldarchive.core.WorldInventory;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import java.io.ByteArrayOutputStream;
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
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How the pushes of one large upload share the objects and end together; real Git, with some pushes replaced. */
class ParallelLfsUploadTest {
    private static final int FILES = 520;
    private static final String HANG = "!sleep 60";
    @TempDir
    Path root;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final WorldId worldId = WorldId.create();
    private final Queue<List<String>> shares = new ConcurrentLinkedQueue<>();
    private final AtomicInteger wholePushes = new AtomicInteger();
    private Step afterPublish = () -> { };
    private Path remote;
    private BackupCapture capture;

    @BeforeEach
    void makeWorldAndRemote() throws Exception {
        Assumptions.assumeTrue(new GitToolProbe(settings(), new SystemGitCommandRunner()).probe().available());
        remote = Files.createDirectories(root.resolve("remote.git"));
        git("init", "--bare", "--quiet");
        Path world = Files.createDirectories(root.resolve("world/region")).getParent();
        for (int region = 0; region < FILES; region++) {
            byte[] contents = new byte[200];
            new Random(region).nextBytes(contents);
            Files.write(world.resolve("region/r." + region + ".0.mca"), contents);
        }
        capture = capture(world);
    }

    private BackupCapture capture(Path world) throws IOException {
        WorldInventory inventory = TestCaptures.inventoryOf(world);
        return new BackupCapture(world, BackupManifest.create(BackupId.create(), worldId, "world",
                Optional.empty(), Instant.parse("2026-09-01T12:00:00Z"), BackupTrigger.MANUAL, inventory.fileCount(),
                inventory.byteCount(), inventory.fileCount(), inventory.contentSha256(), inventory.inventorySha256(),
                Optional.empty()), inventory);
    }

    @AfterEach
    void stopExecutor() {
        executor.shutdownNow();
    }

    @Test
    void theSharesNameEveryObjectOnce() throws Exception {
        assertEquals(SyncStatus.SYNCED, upload((command, _) -> command).syncStatus());

        assertEquals(FILES, storedObjects());
        assertEquals(FILES, shares.stream().flatMap(List::stream).distinct().count());
        assertEquals(List.of(130, 130, 130, 130), shares.stream().map(List::size).sorted().toList());
        assertEquals(0, wholePushes.get());
    }

    @Test
    void oneFailedPushStopsTheOthersAndALaterSyncCompletesTheUpload() throws Exception {
        long start = System.nanoTime();
        DestinationResult failed = upload((command, push) -> push == 0
                ? alias(command, "!echo the remote is full >&2; exit 3")
                : alias(command, HANG));

        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(40), "the other pushes were stopped");
        assertEquals(DestinationStatus.PENDING_SYNC, failed.status());
        assertTrue(failed.message().orElseThrow().contains("the remote is full"), failed.message().orElseThrow());
        assertEquals("", git("for-each-ref"));
        assertSyncCompletes();
    }

    @Test
    void aCancelStopsEveryPushAndALaterSyncCompletesTheUpload() throws Exception {
        CountDownLatch pushing = new CountDownLatch(4);
        FutureTask<DestinationResult> upload = new FutureTask<>(() -> upload((command, _) -> {
            pushing.countDown();
            return alias(command, HANG);
        }));
        Thread uploading = Thread.ofVirtual().start(upload);
        assertTrue(pushing.await(60, TimeUnit.SECONDS));

        uploading.interrupt();
        DestinationResult result = upload.get(40, TimeUnit.SECONDS);

        assertEquals(DestinationStatus.PENDING_SYNC, result.status());
        assertTrue(result.message().orElseThrow().contains("cancelled"), result.message().orElseThrow());
        assertEquals("", git("for-each-ref"));
        assertSyncCompletes();
    }

    /** The repository's limit of 1 second stands for the default of 30, which a share of a slow line can exceed. */
    @Test
    void aTransferThatIsQuietForAWhileIsNotSentAgain() throws Exception {
        WorldGitSnapshotStore local = new WorldGitSnapshotStore(
                settings(), Map.of(), new SystemGitCommandRunner(), executor);
        assertEquals(DestinationStatus.SUCCESS, local.createBackup(capture, ProgressListener.NO_OP).status());
        Path repository = local.repositoryFor(worldId);
        try (LfsTestServer server = new LfsTestServer()) {
            git(repository, GitCommand.Input.NONE, "config", "lfs.url", server.url());
            assertSyncReaches(server);
            server.uploads.clear();
            server.stored.stream().limit(4).toList().forEach(server.stored::remove);
            git(repository, GitCommand.Input.NONE, "config", "lfs.activitytimeout", "1");
            server.answerAfter(Duration.ofSeconds(3));

            assertSyncReaches(server);

            assertEquals(4, server.uploads.size(), "each object is sent once");
        }
    }

    @Test
    void anOlderGitLfsGetsTheObjectIdsAsArguments() throws Exception {
        DestinationResult result = upload(ParallelLfsUploadTest::withoutStdin);

        assertEquals(SyncStatus.SYNCED, result.syncStatus());
        assertEquals(0, wholePushes.get());
        assertEquals(FILES, storedObjects());
    }

    /** A push by ref skips what an earlier backup sent, and would count only what the backups in between sent. */
    @Test
    void anOlderGitLfsSendsAgainWhatTheRemoteLostFromAnEarlierBackup() throws Exception {
        WorldGitSnapshotStore local = new WorldGitSnapshotStore(
                settings(), Map.of(), new SystemGitCommandRunner(), executor);
        assertEquals(DestinationStatus.SUCCESS, local.createBackup(capture, ProgressListener.NO_OP).status());
        Path repository = local.repositoryFor(worldId);
        String first = git(repository, GitCommand.Input.NONE, "rev-parse", snapshotRef()).strip();
        git(repository, GitCommand.Input.NONE, "config", "remote.origin.fetch", "+refs/heads/*:refs/remotes/origin/*");
        assertSyncCompletes();
        Path region = capture.worldDirectory().resolve("region");
        Files.write(region.resolve("r.0.0.mca"), new byte[] {1});
        Files.write(region.resolve("r.1.0.mca"), new byte[] {2});
        String second = backUpAfter(first, local);
        for (int file = 0; file < FILES; file++) {
            if (file != 2) {
                Files.delete(region.resolve("r." + file + ".0.mca"));
            }
        }
        backUpAfter(second, local);
        String shared = capture.inventory().files().getFirst().sha256();
        Path lost = remote.resolve("lfs/objects").resolve(shared.substring(0, 2)).resolve(shared.substring(2, 4))
                .resolve(shared);
        Files.delete(lost);

        DestinationResult synced = store(runner(ParallelLfsUploadTest::withoutStdin))
                .syncSnapshot(worldId, capture.manifest().backupId(), Optional.empty())
                .toCompletableFuture().get(60, TimeUnit.SECONDS);

        assertEquals(SyncStatus.SYNCED, synced.syncStatus(), synced.message().orElse(""));
        assertTrue(Files.exists(lost), "the backup is marked as synced, so the remote has its file again");
    }

    private static GitCommand withoutStdin(GitCommand command, int push) {
        return command.arguments().contains("--stdin")
                ? alias(command, "!echo 'Error: unknown flag: --stdin' >&2; exit 127")
                : command;
    }

    /** Makes a backup with a parent, as versions up to 0.3.1 did, and returns its commit. */
    private String backUpAfter(String parent, WorldGitSnapshotStore local) throws Exception {
        Path repository = local.repositoryFor(worldId);
        capture = capture(capture.worldDirectory());
        assertEquals(DestinationStatus.SUCCESS, local.createBackup(capture, ProgressListener.NO_OP).status());
        String commit = git(repository, GitCommand.Input.NONE, "cat-file", "commit", snapshotRef());
        String child = git(repository, GitCommand.Input.utf8(commit.replaceFirst("\n", "\nparent " + parent + "\n")),
                "hash-object", "-t", "commit", "-w", "--stdin").strip();
        git(repository, GitCommand.Input.NONE, "update-ref", snapshotRef(), child);
        return child;
    }

    /** Only a count shows that the remote took every object, so without a known one each backup goes alone. */
    @Test
    void aGroupIsNotSyncedUnlessGitLfsCountsEveryObject() throws Exception {
        WorldGitSnapshotStore local = new WorldGitSnapshotStore(
                settings(), Map.of(), new SystemGitCommandRunner(), executor);
        List<BackupId> backups = new ArrayList<>();
        for (int backup = 0; backup < 2; backup++) {
            capture = capture(capture.worldDirectory());
            backups.add(capture.manifest().backupId());
            assertEquals(DestinationStatus.SUCCESS, local.createBackup(capture, ProgressListener.NO_OP).status());
        }
        for (String report : List.of("", "Uploading LFS objects: done.", "Git LFS: (130 of 130 files) 25 KB / 25 KB",
                "Uploading LFS objects: 100% (130/130), done.\rUploading LFS objects:  99% (129/130)",
                "Uploading LFS objects:  99% (129/130)\n  (missing) data/x% (130/130) y.dat (ab12)",
                "Uploading LFS objects:  99% (129/130)\n  (missing) data/a: 100% (130/130) (ab12)",
                "Uploading LFS objects:  99% (129/130)\n* data/a: 100% (130/130)")) {
            assertEquals(Set.of(), syncTogether(backups, report), report);
            assertEquals("", git("for-each-ref"), report);
        }
        assertEquals(Set.copyOf(backups), syncTogether(backups, "Uploading LFS objects: 100% (130/130), done."));
    }

    /** The answer of each push by object ID is only this report. The shell on Windows drops a raw carriage return. */
    private Set<BackupId> syncTogether(List<BackupId> backups, String report) throws Exception {
        String escaped = report.replace("\r", "\\r").replace("\n", "\\n");
        return store(runner((command, _) -> alias(command, "!printf '%b\\n' '" + escaped + "'")))
                .syncSnapshots(worldId, backups).toCompletableFuture().get(60, TimeUnit.SECONDS).synced();
    }

    /** Git LFS would send a cut-short object under its full name when it is asked for the object alone. */
    @Test
    void anObjectCutShortBeforeTheUploadIsRefused() throws Exception {
        afterPublish = () -> {
            try (Stream<Path> files = Files.walk(root.resolve("git"))) {
                Path object = files.filter(file -> file.toString().contains("objects") && Files.isRegularFile(file)
                        && file.getFileName().toString().length() == 64).findFirst().orElseThrow();
                assertTrue(object.toFile().setWritable(true));
                Files.write(object, new byte[] {1});
            }
        };

        DestinationResult result = upload((command, _) -> command);

        assertEquals(DestinationStatus.PENDING_SYNC, result.status());
        assertTrue(result.message().orElseThrow().contains("damaged on this computer"), result.message().orElseThrow());
        assertEquals("", git("for-each-ref"));
    }

    /** A host may refuse a branch whose older commits point at unknown objects. */
    @Test
    void aSnapshotWithAParentSendsTheObjectsOfItsParentToo() throws Exception {
        WorldGitSnapshotStore local = new WorldGitSnapshotStore(
                settings(), Map.of(), new SystemGitCommandRunner(), executor);
        assertEquals(DestinationStatus.SUCCESS, local.createBackup(capture, ProgressListener.NO_OP).status());
        BackupId parentBackup = capture.manifest().backupId();
        Path repository = local.repositoryFor(worldId);
        String parent = git(repository, GitCommand.Input.NONE, "rev-parse", snapshotRef()).strip();
        Files.write(capture.worldDirectory().resolve("region/r.0.0.mca"), new byte[] {1, 2, 3});
        backUpAfter(parent, local);

        GitGroupSync together = store(new SystemGitCommandRunner())
                .syncSnapshots(worldId, List.of(parentBackup, capture.manifest().backupId()))
                .toCompletableFuture().get(60, TimeUnit.SECONDS);
        DestinationResult synced = store(new SystemGitCommandRunner())
                .syncSnapshot(worldId, capture.manifest().backupId(), Optional.empty())
                .toCompletableFuture().get(60, TimeUnit.SECONDS);

        assertEquals(Set.of(), together.synced(), "a push by object ID would leave out the objects of the parent");
        assertEquals(SyncStatus.SYNCED, synced.syncStatus());
        assertEquals(FILES + 1, storedObjects());
    }

    private String snapshotRef() {
        return GitSnapshot.refName(worldId, capture.manifest().backupId());
    }

    private void assertSyncCompletes() throws Exception {
        DestinationResult synced = store(new SystemGitCommandRunner())
                .syncSnapshot(worldId, capture.manifest().backupId(), Optional.empty())
                .toCompletableFuture().get(60, TimeUnit.SECONDS);
        assertEquals(SyncStatus.SYNCED, synced.syncStatus());
        assertEquals(FILES, storedObjects());
    }

    private void assertSyncReaches(LfsTestServer server) throws Exception {
        DestinationResult synced = store(new SystemGitCommandRunner())
                .syncSnapshot(worldId, capture.manifest().backupId(), Optional.empty())
                .toCompletableFuture().get(60, TimeUnit.SECONDS);
        assertEquals(SyncStatus.SYNCED, synced.syncStatus(), synced.message().orElse(""));
        assertEquals(FILES, server.stored.size());
    }

    private interface Step {
        void run() throws IOException;
    }

    /** Turns the command of one push by object ID, numbered in starting order, into what runs in its place. */
    private interface Replacement {
        GitCommand of(GitCommand command, int push);
    }

    private DestinationResult upload(Replacement replacement) throws InterruptedException {
        return store(runner(replacement)).createBackup(capture, ProgressListener.NO_OP);
    }

    private GitCommandRunner runner(Replacement replacement) {
        SystemGitCommandRunner system = new SystemGitCommandRunner();
        AtomicInteger pushes = new AtomicInteger();
        return new GitCommandRunner() {
            @Override
            public GitCommandResult run(GitCommand command) throws IOException, InterruptedException {
                if (command.arguments().contains("update-ref")) {
                    GitCommandResult published = system.run(command);
                    afterPublish.run();
                    return published;
                }
                assertEquals(command.arguments().containsAll(List.of("lfs", "push")), command.lfsUpload());
                if (!command.lfsUpload()) {
                    return system.run(command);
                }
                if (!command.arguments().contains("--object-id")) {
                    wholePushes.incrementAndGet();
                    return system.run(command);
                }
                ByteArrayOutputStream input = new ByteArrayOutputStream();
                command.standardInput().writeTo(input);
                shares.add(input.toString(StandardCharsets.UTF_8).lines().toList());
                return system.run(replacement.of(command, pushes.getAndIncrement()));
            }

            @Override
            public GitCommandResult stream(GitCommand command, OutputReader reader)
                    throws IOException, InterruptedException, GitStorageException {
                return system.stream(command, reader);
            }
        };
    }

    private static GitCommand alias(GitCommand command, String script) {
        return new GitCommand(List.of("git", "-c", "alias.replaced=" + script, "replaced"), command.workingDirectory(),
                command.environment(), GitCommand.Input.NONE, command.idleTimeout(), command.lfsUpload(),
                command.maximumOutputBytes());
    }

    private WorldGitSnapshotStore store(GitCommandRunner runner) {
        return new WorldGitSnapshotStore(settings(), Map.of(worldId, remote.toString()), runner, executor);
    }

    private GitBackendSettings settings() {
        return new GitBackendSettings(true, root.resolve("git"), FolderOrigin.DEFAULT, "git", "origin",
                Optional.empty(), GitDestinationConfig.DEFAULT_LFS_PATTERNS, Duration.ofSeconds(120), 4 * 1_024 * 1_024);
    }

    private long storedObjects() throws IOException {
        try (Stream<Path> files = Files.walk(remote.resolve("lfs/objects"))) {
            return files.filter(Files::isRegularFile).count();
        }
    }

    private String git(String... arguments) throws Exception {
        return git(remote, GitCommand.Input.NONE, arguments);
    }

    private String git(Path repository, GitCommand.Input input, String... arguments) throws Exception {
        GitCommandResult result = new SystemGitCommandRunner().run(new GitCommand(
                Stream.concat(Stream.of("git", "--git-dir=" + repository), Stream.of(arguments)).toList(), root, Map.of(),
                input, Optional.empty(), false, 1_024 * 1_024));
        assertTrue(result.successful(), result.standardError());
        return result.standardOutput();
    }
}
