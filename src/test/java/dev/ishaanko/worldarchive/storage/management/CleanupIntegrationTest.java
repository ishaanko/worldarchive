package dev.ishaanko.worldarchive.storage.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.catalog.FileBackupCatalog;
import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.TriggerConfig;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.config.ZipDestinationConfig;
import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.core.LockingWorldOperationGate;
import dev.ishaanko.worldarchive.core.TestCaptures;
import dev.ishaanko.worldarchive.core.WorldInventory;
import dev.ishaanko.worldarchive.importing.FileBackupImportService;
import dev.ishaanko.worldarchive.importing.FileImportSourceRegistry;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitBackendSettings;
import dev.ishaanko.worldarchive.storage.git.SystemGitCommandRunner;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupArtifact;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStore;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStoreResolver;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class CleanupIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-09-10T12:00:00Z");
    private static final StoragePolicy KEEP_ONE_DAILY = new StoragePolicy(1, 1, 0, 0);
    private static final StoragePolicy KEEP_ONLY_SAFETY_FLOOR = new StoragePolicy(1, 0, 0, 0);

    @TempDir
    Path temporaryDirectory;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private WorldId worldId;
    private Path remote;
    private WorldGitSnapshotStore git;
    private ZipBackupStore zipStore;
    private FileBackupCatalog catalog;
    private FileBackupDeletionRegistry deletions;

    @BeforeEach
    void setUp() throws Exception {
        worldId = WorldId.create();
        remote = temporaryDirectory.resolve("remote.git");
        nativeGit("init", "--bare", remote.toString());
        git = new WorldGitSnapshotStore(
                new GitBackendSettings(
                        true,
                        temporaryDirectory.resolve("git"),
                        FolderOrigin.DEFAULT,
                        "git",
                        "origin",
                        Optional.empty(),
                        GitDestinationConfig.DEFAULT_LFS_PATTERNS,
                        GitBackendSettings.DEFAULT_COMMAND_TIMEOUT,
                        GitBackendSettings.DEFAULT_MAXIMUM_OUTPUT_BYTES),
                Map.of(worldId, remote.toUri().toString()),
                new SystemGitCommandRunner(),
                executor);
        Assumptions.assumeTrue(await(git.probeTools()).available(), "git and git-lfs required");
        zipStore = new ZipBackupStore(temporaryDirectory.resolve("archives"), FolderOrigin.DEFAULT);
        catalog = new FileBackupCatalog(temporaryDirectory.resolve("catalog.json"));
        deletions = new FileBackupDeletionRegistry(temporaryDirectory.resolve("deleted.txt"));
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    void unprotectedBackupsLoseLocalCopiesAndStayListedOnTheRemote() throws Exception {
        BackupId oldest = backup(3, true);
        BackupId middle = backup(2, true);
        BackupId newest = backup(1, true);
        assertEquals(6, lfsObjectCount());

        ManagedStorageService service = service(KEEP_ONE_DAILY);
        CleanupPlan plan = await(service.prepareCleanup(worldId));
        assertEquals(Set.of(newest), plan.protectedBackups());
        Map<BackupId, CleanupItem> items = plan.items().stream()
                .collect(Collectors.toMap(CleanupItem::backupId, item -> item));
        for (BackupId removed : List.of(oldest, middle)) {
            assertTrue(items.get(removed).removeGit() && items.get(removed).removeZip());
            assertFalse(items.get(removed).removesRestorePoint(),
                    "the synchronized remote copy remains a restore point");
        }
        assertFalse(items.get(newest).removesRestorePoint(),
                "the protected backup is only offered as a local Git eviction");

        CleanupResult result = await(service.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.of(oldest, middle))));
        assertEquals(Map.of(), result.failures());

        assertEquals(Set.of(oldest, middle, newest), remoteBackupIds(), "cleanup never touches the remote");
        for (BackupId removed : List.of(oldest, middle)) {
            BackupRecord record = catalog.find(removed).orElseThrow();
            assertEquals(List.of(DestinationType.GIT), record.result().destinations().stream()
                    .map(DestinationResult::destination).toList());
            assertFalse(deletions.marked().contains(removed));
        }
        assertEquals(Set.of(newest), await(git.listSnapshots(Optional.of(worldId))).stream()
                .map(snapshot -> snapshot.backupId()).collect(Collectors.toSet()));
        assertEquals(1, zipStore.listArchives().size());
        assertEquals(2, lfsObjectCount(), "only the newest snapshot's objects remain");
        assertTrue(await(git.verifyCurrentSnapshot(worldId, newest)).valid());
        assertTrue(result.reclaimedBytes() > 0);

        imports().rebuildLocal().toCompletableFuture().get(30, TimeUnit.SECONDS);
        assertEquals(3, catalog.list(worldId).size());
        assertEquals(1, await(git.listSnapshots(Optional.of(worldId))).size());
    }

    @Test
    void aLocalSnapshotThatNoListedBackupOwnsKeepsEveryProtectedLocalGitCopy() throws Exception {
        BackupId older = backup(2, true);
        BackupId newest = backup(1, true);
        BackupId failedGit = backup(3, true);
        catalog.update(failedGit, record -> new BackupRecord(record.manifest(), new BackupResult(failedGit, worldId,
                List.of(DestinationResult.failed(DestinationType.GIT, "Git failed after the snapshot was published"),
                        record.result().destinations().get(1)),
                record.result().completedAt())));
        snapshotOnly(4);

        CleanupPlan plan = await(service(KEEP_ONLY_SAFETY_FLOOR).prepareCleanup(worldId));

        Map<BackupId, CleanupItem> items = plan.items().stream()
                .collect(Collectors.toMap(CleanupItem::backupId, item -> item));
        assertFalse(items.containsKey(newest), "the protected newest backup keeps its local Git copy");
        assertTrue(items.get(older).removeGit() && items.get(older).removeZip());
        assertTrue(!items.get(failedGit).removeGit() && items.get(failedGit).removeZip());
        assertFalse(plan.targetReachable());
    }

    @Test
    void aRemoteThatLostTheSnapshotKeepsItsLastLocalGitCopy() throws Exception {
        BackupId safety = backup(3, true);
        BackupId protectedGitOnly = backup(1, false);
        BackupId unprotectedGitOnly = backup(2, false);
        nativeGit("--git-dir=" + remote, "update-ref", "-d", remoteRef(protectedGitOnly));
        ManagedStorageService service = service(new StoragePolicy(1, 1, 0, 0));

        CleanupPlan plan = await(service.prepareCleanup(worldId));
        nativeGit("--git-dir=" + remote, "update-ref", "-d", remoteRef(unprotectedGitOnly));
        CleanupResult result = await(service.applyCleanup(new CleanupRequest(plan.confirmationToken(),
                plan.items().stream().map(CleanupItem::backupId).collect(Collectors.toSet()))));

        assertTrue(plan.items().stream().noneMatch(item -> item.backupId().equals(protectedGitOnly)),
                "the preview checks the remote before offering a protected backup's last local copy");
        assertTrue(result.failures().get(unprotectedGitOnly).contains("no longer has this backup"),
                result.failures().toString());
        assertEquals(Set.of(safety, protectedGitOnly, unprotectedGitOnly), await(git.listSnapshots(Optional.of(worldId)))
                .stream().map(snapshot -> snapshot.backupId()).collect(Collectors.toSet()));
        assertTrue(catalog.find(unprotectedGitOnly).isPresent());
    }

    @Test
    void aProtectedBackupWhoseZipWasDamagedSinceThePreviewKeepsItsLocalGitCopy() throws Exception {
        BackupId intact = localBackup(3);
        BackupId damaged = localBackup(2);
        BackupId safetyFloor = localBackup(1);
        ManagedStorageService service = service(new StoragePolicy(1, 3, 0, 0));
        CleanupPlan plan = await(service.prepareCleanup(worldId));
        assertEquals(safetyFloor, plan.verifiedSafetyFloor());
        assertTrue(plan.items().stream().allMatch(item -> item.removeGit() && !item.removesRestorePoint()));
        assertEquals(3, plan.items().size());
        BackupRecord damagedRecord = catalog.find(damaged).orElseThrow();
        BackupRecord floorRecord = catalog.find(safetyFloor).orElseThrow();
        damageZip(damaged);
        damageZip(safetyFloor);

        CleanupResult result = await(service.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.of(intact, damaged, safetyFloor))));

        assertEquals(Set.of(damaged, safetyFloor), result.failures().keySet());
        result.failures().values().forEach(reason -> assertTrue(reason.contains("ZIP"), reason));
        assertEquals(Set.of(damaged, safetyFloor), await(git.listSnapshots(Optional.of(worldId))).stream()
                .map(snapshot -> snapshot.backupId()).collect(Collectors.toSet()));
        assertTrue(await(git.verifyCurrentSnapshot(worldId, damaged)).valid());
        assertTrue(await(git.verifyCurrentSnapshot(worldId, safetyFloor)).valid());
        assertEquals(damagedRecord, catalog.find(damaged).orElseThrow());
        assertEquals(floorRecord, catalog.find(safetyFloor).orElseThrow());
        assertEquals(3, zipStore.listArchives().size());
    }

    @Test
    void aZipGoesOnlyWhenTheGitCopyThatFailedToBeRecordedIsGood() throws Exception {
        BackupId damaged = withFailedGit(backup(4, true));
        BackupId good = withFailedGit(backup(3, true));
        backup(1, true);
        ManagedStorageService service = service(KEEP_ONLY_SAFETY_FLOOR);
        CleanupPlan plan = await(service.prepareCleanup(worldId));
        assertTrue(plan.items().stream().noneMatch(CleanupItem::removesRestorePoint), plan.items().toString());
        BackupRecord damagedRecord = catalog.find(damaged).orElseThrow();
        String region = sha256(("region " + damaged).getBytes(StandardCharsets.UTF_8));
        Path object = git.repositoryFor(worldId).resolve("lfs").resolve("objects")
                .resolve(region.substring(0, 2)).resolve(region.substring(2, 4)).resolve(region);
        Files.write(object, new byte[(int) Files.size(object)]);

        CleanupResult result = await(service.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.of(damaged, good))));

        assertEquals(Set.of(damaged), result.failures().keySet(), result.failures().toString());
        assertEquals(damagedRecord, catalog.find(damaged).orElseThrow());
        assertEquals(2, zipStore.listArchives().size());
        DestinationResult kept = catalog.find(good).orElseThrow().result().destinations().getFirst();
        assertTrue(kept.destination() == DestinationType.GIT && kept.isDurable(), kept.toString());
        assertFalse(deletions.marked().contains(good));
        assertTrue(await(git.verifyCurrentSnapshot(worldId, good)).valid());
    }

    private BackupId withFailedGit(BackupId backupId) throws Exception {
        catalog.update(backupId, record -> record.withDestinations(List.of(
                DestinationResult.failed(DestinationType.GIT, "Git failed after the snapshot was published"),
                record.result().destination(DestinationType.ZIP).orElseThrow())));
        return backupId;
    }

    private BackupId localBackup(int daysAgo) throws Exception {
        BackupId backupId = backup(daysAgo, true);
        catalog.update(backupId, record -> record.withDestinations(record.result().destinations().stream()
                .map(copy -> copy.destination() == DestinationType.GIT
                        ? DestinationResult.success(DestinationType.GIT, copy.artifactId().orElseThrow())
                                .withVerification(VerificationStatus.VERIFIED)
                        : copy)
                .toList()));
        return backupId;
    }

    private void damageZip(BackupId backupId) throws Exception {
        try (Stream<Path> files = Files.walk(temporaryDirectory.resolve("archives"))) {
            Path archive = files.filter(path -> path.getFileName().toString().endsWith(backupId + ".zip"))
                    .findFirst()
                    .orElseThrow();
            byte[] bytes = Files.readAllBytes(archive);
            bytes[bytes.length / 2] ^= 0x10;
            Files.write(archive, bytes);
        }
    }

    private BackupId backup(int daysAgo, boolean withZip) throws Exception {
        BackupId backupId = BackupId.create();
        Path source = Files.createDirectories(temporaryDirectory.resolve("world-" + backupId));
        byte[] level = ("level " + backupId).getBytes(StandardCharsets.UTF_8);
        byte[] region = ("region " + backupId).getBytes(StandardCharsets.UTF_8);
        Files.write(source.resolve("level.dat"), level);
        Files.write(source.resolve("r.0.0.mca"), region);
        WorldInventory inventory = WorldInventory.create(List.of(
                new WorldInventory.Entry("level.dat", level.length, sha256(level)),
                new WorldInventory.Entry("r.0.0.mca", region.length, sha256(region))));
        BackupManifest manifest = BackupManifest.create(
                backupId,
                worldId,
                "Cleanup World",
                Optional.empty(),
                NOW.minus(Duration.ofDays(daysAgo)),
                BackupTrigger.SCHEDULED,
                inventory.fileCount(),
                inventory.byteCount(),
                inventory.fileCount(),
                inventory.contentSha256(),
                inventory.inventorySha256(),
                Optional.empty());
        BackupCapture capture = TestCaptures.of(source, manifest);
        DestinationResult gitResult = git.createBackup(capture, ProgressListener.NO_OP);
        assertEquals(SyncStatus.SYNCED, gitResult.syncStatus());
        List<DestinationResult> destinations = new ArrayList<>();
        destinations.add(gitResult);
        if (withZip) {
            ZipBackupArtifact artifact = zipStore.create(capture, bytes -> {
            });
            destinations.add(DestinationResult.success(DestinationType.ZIP, artifact.artifactId())
                    .withVerification(VerificationStatus.VERIFIED));
        }
        catalog.add(new BackupRecord(manifest, new BackupResult(backupId, worldId, destinations, NOW)));
        return backupId;
    }

    private void snapshotOnly(int daysAgo) throws Exception {
        BackupId backupId = backup(daysAgo, false);
        catalog.updateAll(Map.of(backupId, current -> Optional.empty()));
    }

    private ManagedStorageService service(StoragePolicy policy) {
        WorldConfig world = new WorldConfig(
                worldId,
                true,
                temporaryDirectory.resolve("live-world"),
                Optional.of(remote.toUri().toString()),
                Optional.empty(),
                policy);
        WorldArchiveConfig config = new WorldArchiveConfig(
                TriggerConfig.defaults(),
                GitDestinationConfig.defaults(),
                ZipDestinationConfig.defaults(),
                List.of(world));
        return new ManagedStorageService(
                () -> config,
                catalog,
                deletions,
                git,
                ignored -> zipStore,
                new FileStorageHistoryStore(temporaryDirectory.resolve("history")),
                new LockingWorldOperationGate(),
                executor,
                Clock.fixed(NOW, ZoneOffset.UTC),
                ZoneOffset.UTC);
    }

    private FileBackupImportService imports() {
        ZipBackupStoreResolver stores = new ZipBackupStoreResolver() {
            @Override
            public ZipBackupStore store(WorldId ignored) {
                return zipStore;
            }

            @Override
            public ZipBackupStore defaultStore() {
                return zipStore;
            }
        };
        return new FileBackupImportService(
                catalog,
                new FileImportSourceRegistry(temporaryDirectory.resolve("sources.json")),
                deletions,
                git,
                stores,
                () -> Set.of(worldId),
                new LockingWorldOperationGate(),
                executor,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private String remoteRef(BackupId backupId) throws Exception {
        return nativeGit("--git-dir=" + remote, "for-each-ref", "--format=%(refname)", "refs/heads/backups/")
                .lines()
                .filter(line -> line.endsWith(backupId.toString()))
                .findFirst()
                .orElseThrow();
    }

    private Set<BackupId> remoteBackupIds() throws Exception {
        return nativeGit("--git-dir=" + remote, "for-each-ref", "--format=%(refname)", "refs/heads/backups/")
                .lines()
                .filter(line -> !line.isBlank())
                .map(line -> BackupId.parse(line.substring(line.length() - 36)))
                .collect(Collectors.toSet());
    }

    private long lfsObjectCount() throws Exception {
        Path objects = git.repositoryFor(worldId).resolve("lfs").resolve("objects");
        if (!Files.isDirectory(objects)) {
            return 0;
        }
        try (Stream<Path> paths = Files.walk(objects)) {
            return paths.filter(Files::isRegularFile).count();
        }
    }

    private String nativeGit(String... arguments) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command)
                .directory(temporaryDirectory.toFile())
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
        return output;
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(60, TimeUnit.SECONDS);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
