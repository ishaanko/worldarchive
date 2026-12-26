package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.TestWorld.assertSameFiles;
import static dev.ishaanko.worldarchive.e2e.TestWorld.bytes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.storage.management.CleanupItem;
import dev.ishaanko.worldarchive.storage.management.CleanupPlan;
import dev.ishaanko.worldarchive.storage.management.CleanupRequest;
import dev.ishaanko.worldarchive.storage.management.CleanupResult;
import dev.ishaanko.worldarchive.storage.management.StorageForecast;
import dev.ishaanko.worldarchive.storage.management.StorageOverview;
import dev.ishaanko.worldarchive.support.FileSystemSafety;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class CleanupEndToEndTest {
    private static final StoragePolicy TIGHT = new StoragePolicy(1_024, 1, 0, 0);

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
    void cleanupKeepsLabeledBackupsAndDeletesOnlyWhatWasSelected() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Crowded");
        engine = start(Engine.defaultConfig(Engine.world(world.id(), world.path(), Optional.empty(), TIGHT)));
        Map<String, byte[]> labeledFiles = world.files();
        List<BackupId> days = backupOnFourDays(world, Optional.of("Base"));
        BackupId labeled = days.get(0);

        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));

        Map<BackupId, CleanupItem> items = plan.items().stream()
                .collect(Collectors.toMap(CleanupItem::backupId, Function.identity()));
        assertTrue(plan.protectedBackups().containsAll(List.of(labeled, days.get(3))));
        for (BackupId unprotected : List.of(days.get(1), days.get(2))) {
            assertTrue(items.get(unprotected).removeZip() && items.get(unprotected).removeGit());
        }
        for (BackupId kept : plan.protectedBackups()) {
            assertTrue(!items.containsKey(kept) || !items.get(kept).removeZip(), kept.toString());
        }
        CleanupResult result = await(engine.cleanup.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.of(days.get(1)))));

        assertTrue(result.failures().isEmpty(), result.failures().toString());
        assertEquals(Set.of(labeled, days.get(2), days.get(3)), backupIds(world));
        assertSameFiles(labeledFiles, await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(labeled, engine.saves, "Crowded base"),
                ProgressListener.NO_OP)).restoredWorldDirectory());
    }

    @Test
    void theGitCopyOfALabeledBackupWhoseZipIsDamagedIsNeverOffered() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Labeled");
        engine = start(Engine.defaultConfig(Engine.world(world.id(), world.path(), Optional.empty(), TIGHT)));
        Map<String, byte[]> labeledFiles = world.files();
        BackupId labeled = backupOnFourDays(world, Optional.of("Base")).getFirst();
        Path archive = archiveOf(world, labeled);
        byte[] damaged = Files.readAllBytes(archive);
        damaged[damaged.length / 2] ^= 0x10;
        Files.write(archive, damaged);
        BackupResult verified = await(engine.recovery.verifyBackup(labeled, ProgressListener.NO_OP));
        assertEquals(VerificationStatus.FAILED, verified.destinations().stream()
                .filter(copy -> copy.destination() == DestinationType.ZIP)
                .findFirst().orElseThrow().verificationStatus(), verified.destinations().toString());

        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        assertTrue(plan.items().stream().noneMatch(item -> item.backupId().equals(labeled) && item.removeGit()),
                plan.items().toString());
        await(engine.cleanup.applyCleanup(new CleanupRequest(plan.confirmationToken(),
                Set.copyOf(plan.items().stream().map(CleanupItem::backupId).toList()))));

        assertSameFiles(labeledFiles, await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(labeled, engine.saves, "Labeled base"),
                ProgressListener.NO_OP)).restoredWorldDirectory());
    }

    /** A restore opens the name in the backup list, so an archive under another name is no copy to rely on. */
    @Test
    void aRenamedZipDoesNotReplaceTheLocalGitCopy() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Renamed");
        engine = start(Engine.defaultConfig(Engine.world(world.id(), world.path(), Optional.empty(), TIGHT)));
        Map<String, byte[]> labeledFiles = world.files();
        BackupId labeled = backupOnFourDays(world, Optional.of("Base")).getFirst();
        Path zip = archiveOf(world, labeled);
        Files.move(zip, zip.resolveSibling(zip.getFileName().toString().replace("Base", "Before the Nether")));

        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        CleanupResult result = await(engine.cleanup.applyCleanup(new CleanupRequest(plan.confirmationToken(),
                Set.copyOf(plan.items().stream().map(CleanupItem::backupId).toList()))));

        assertEquals(Set.of(labeled), result.failures().keySet(), result.failures().toString());
        assertSameFiles(labeledFiles, restored(labeled, "Renamed base"));
    }

    private enum NamedZip {
        GOOD, DAMAGED, MISSING
    }

    /** 0.1.0 named archives differently, so an old one and an imported one of the same backup can lie side by side. */
    @ParameterizedTest
    @EnumSource
    void ofTwoArchivesOfOneBackupTheListedOneCounts(NamedZip named) throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Twice");
        engine = start(Engine.defaultConfig(Engine.world(world.id(), world.path(), Optional.empty(), TIGHT)));
        Map<String, byte[]> labeledFiles = world.files();
        List<BackupId> days = backupOnFourDays(world, Optional.of("Base"));
        BackupId labeled = days.getFirst();
        for (BackupId twice : List.of(labeled, days.getLast())) {
            Path zip = archiveOf(world, twice);
            Files.copy(zip, zip.resolveSibling("20260901T120000000Z_" + twice + ".zip"));
        }
        Path zip = engine.zipFolder(world.id()).resolve(engine.catalog.find(labeled).orElseThrow().result()
                .destination(DestinationType.ZIP).orElseThrow().artifactId().orElseThrow());
        if (named == NamedZip.DAMAGED) {
            byte[] damaged = Files.readAllBytes(zip);
            damaged[damaged.length / 2] ^= 0x10;
            Files.write(zip, damaged);
        } else if (named == NamedZip.MISSING) {
            Files.delete(zip);
        }

        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        assertTrue(plan.items().stream().anyMatch(item -> item.backupId().equals(labeled) && item.removeGit()));
        CleanupResult result = await(engine.cleanup.applyCleanup(new CleanupRequest(plan.confirmationToken(),
                Set.copyOf(plan.items().stream().map(CleanupItem::backupId).toList()))));

        assertEquals(named == NamedZip.GOOD ? Set.of() : Set.of(labeled), result.failures().keySet());
        assertEquals(named == NamedZip.GOOD ? 0 : 1, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
        assertSameFiles(labeledFiles, restored(labeled, "Twice base"));
    }

    @Test
    void cleanupLeavesTheRemoteCopyAndKeepsTheBackupListed() throws Exception {
        Path remote = root.resolve("remote.git");
        Files.createDirectories(remote);
        new ProcessBuilder("git", "init", "--bare", "--quiet", remote.toString()).start().waitFor();
        TestWorld world = TestWorld.create(root.resolve("saves"), "Mirrored");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), TIGHT)));
        Map<String, byte[]> oldest = world.files();
        List<BackupId> days = backupOnFourDays(world, Optional.empty());

        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        assertTrue(plan.items().stream().anyMatch(item -> item.backupId().equals(days.get(0))));
        CleanupResult result = await(engine.cleanup.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.of(days.get(0)))));

        assertTrue(result.failures().isEmpty(), result.failures().toString());
        BackupRecord remoteOnly = engine.catalog.find(days.get(0)).orElseThrow();
        assertEquals(
                List.of(DestinationType.GIT),
                remoteOnly.result().destinations().stream().map(destination -> destination.destination()).toList());
        assertSameFiles(oldest, await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(days.get(0), engine.saves, "Mirrored first"),
                ProgressListener.NO_OP)).restoredWorldDirectory());
    }

    @Test
    void aRemoteThatCannotBeReachedKeepsEveryCopyOfTheBackupsThatRelyOnIt() throws Exception {
        Path remote = root.resolve("remote.git");
        Files.createDirectories(remote);
        new ProcessBuilder("git", "init", "--bare", "--quiet", remote.toString()).start().waitFor();
        TestWorld world = TestWorld.create(root.resolve("saves"), "Offline");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), TIGHT)));
        List<BackupId> days = backupOnFourDays(world, Optional.empty());
        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        BackupRecord oldest = engine.catalog.find(days.getFirst()).orElseThrow();
        Files.move(remote, root.resolve("unplugged.git"));

        CleanupResult result = await(engine.cleanup.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.of(days.getFirst()))));

        String reason = result.failures().getOrDefault(days.getFirst(), "");
        assertTrue(reason.contains("could not be reached"), result.failures().toString());
        assertEquals(oldest, engine.catalog.find(days.getFirst()).orElseThrow());
        assertEquals(4, zipArchives(world));
    }

    @Test
    void aSelectionThatSplitsTheProtectedGitCopiesDeletesNothing() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Grouped");
        engine = start(Engine.defaultConfig(Engine.world(world.id(), world.path(), Optional.empty(), TIGHT)));
        backupOnFourDays(world, Optional.of("Base"));
        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        List<BackupId> protectedGit = plan.items().stream()
                .filter(item -> item.removeGit() && plan.protectedBackups().contains(item.backupId()))
                .map(CleanupItem::backupId)
                .toList();
        assertTrue(protectedGit.size() > 1, plan.items().toString());
        List<BackupRecord> before = engine.records(world.id());

        ExecutionException refused = assertThrows(ExecutionException.class, () -> await(engine.cleanup.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.of(protectedGit.getFirst())))));

        assertTrue(refused.getCause().getMessage().contains("every protected backup"), refused.toString());
        assertEquals(before, engine.records(world.id()));
        assertEquals(4, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
        assertEquals(4, zipArchives(world));
    }

    @Test
    void aPreviewThatWentStaleDeletesNothing() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Stale");
        engine = start(Engine.defaultConfig(Engine.world(world.id(), world.path(), Optional.empty(), TIGHT)));
        List<BackupId> days = backupOnFourDays(world, Optional.empty());
        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        assertFalse(plan.items().isEmpty());
        engine.clock.advance(Duration.ofMinutes(1));
        world.write("level.dat", bytes(4_096, 77));
        BackupId newest = engine.backupNow(world, BackupTrigger.MANUAL).backupId();

        assertThrows(ExecutionException.class, () -> await(engine.cleanup.applyCleanup(new CleanupRequest(
                plan.confirmationToken(),
                Set.copyOf(plan.items().stream().map(CleanupItem::backupId).toList())))));

        List<BackupId> expected = new ArrayList<>(days);
        expected.add(newest);
        assertEquals(Set.copyOf(expected), backupIds(world));
    }

    @Test
    void cleanupDeletesNothingWhenTheNewestVerifiedBackupWasDamagedSinceThePreview() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Rotted");
        engine = start(Engine.onlyDestination(
                DestinationType.ZIP, Engine.world(world.id(), world.path(), Optional.empty(), TIGHT)));
        List<BackupId> days = backupOnFourDays(world, Optional.empty());
        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        Path newest = archiveOf(world, days.getLast());
        byte[] damaged = Files.readAllBytes(newest);
        damaged[damaged.length / 2] ^= 0x10;
        Files.write(newest, damaged);

        ExecutionException refused = assertThrows(ExecutionException.class, () -> await(engine.cleanup.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.of(days.getFirst())))));

        assertTrue(refused.getCause().getMessage().contains("nothing was deleted"), refused.toString());
        assertEquals(Set.copyOf(days), backupIds(world));
        assertEquals(4, zipArchives(world));
    }

    @Test
    void cleanupNeverLeavesARecordWhoseCopiesAreAllGone() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Phantom");
        engine = start(Engine.defaultConfig(Engine.world(world.id(), world.path(), Optional.empty(), TIGHT)));
        List<BackupId> days = backupOnFourDays(world, Optional.empty());
        BackupId oldest = days.getFirst();
        try (Stream<Path> files = Files.walk(engine.zipFolder(world.id()))) {
            for (Path file : files.filter(path -> path.getFileName().toString().contains(oldest.toString())).toList()) {
                Files.delete(file);
            }
        }

        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        CleanupItem item = plan.items().stream()
                .filter(candidate -> candidate.backupId().equals(oldest))
                .findFirst()
                .orElseThrow();
        assertTrue(item.removesRestorePoint(), "the preview must not promise another copy");
        CleanupResult result = await(engine.cleanup.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.of(oldest))));

        assertTrue(result.failures().isEmpty(), result.failures().toString());
        assertTrue(engine.catalog.find(oldest).isEmpty(), "a backup with no copy left must leave the catalog");
        Path marks = engine.catalogFile().resolveSibling("deleted-backups.txt");
        assertTrue(Files.readString(marks).contains(oldest.toString()), "a rebuild must not list it again");
    }

    @Test
    void aZipArchiveThatCannotBeDeletedKeepsItsBackupListedAndTheRestIsCleaned() throws Exception {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Sticky");
        engine = start(Engine.defaultConfig(Engine.world(world.id(), world.path(), Optional.empty(), TIGHT)));
        Map<String, byte[]> first = world.files();
        List<BackupId> days = backupOnFourDays(world, Optional.empty());
        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        Set<BackupId> selected = Set.copyOf(plan.items().stream().map(CleanupItem::backupId).toList());
        Path folder = engine.zipFolder(world.id()).resolve(world.id().toString());
        Set<PosixFilePermission> writable = Files.getPosixFilePermissions(folder);
        CleanupResult result;
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            Assumptions.assumeFalse(Files.isWritable(folder), "permissions do not apply to this user");
            result = await(engine.cleanup.applyCleanup(new CleanupRequest(plan.confirmationToken(), selected)));
        } finally {
            Files.setPosixFilePermissions(folder, writable);
        }

        assertEquals(Set.copyOf(plan.items().stream().filter(CleanupItem::removeZip).map(CleanupItem::backupId).toList()),
                result.failures().keySet());
        for (BackupId backupId : selected) {
            assertEquals(List.of(DestinationType.ZIP), engine.catalog.find(backupId).orElseThrow()
                    .result().destinations().stream().map(destination -> destination.destination()).toList());
        }
        assertEquals(Set.copyOf(days), backupIds(world));
        assertSameFiles(first, await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(days.getFirst(), engine.saves, "Sticky first"),
                ProgressListener.NO_OP)).restoredWorldDirectory());
    }

    @Test
    void aZipArchiveThatCannotBeDeletedIsListedAgainWhenTheDeletedBackupListCannotBeChanged() throws Exception {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path remote = root.resolve("remote.git");
        Files.createDirectories(remote);
        new ProcessBuilder("git", "init", "--bare", "--quiet", remote.toString()).start().waitFor();
        TestWorld world = TestWorld.create(root.resolve("saves"), "Stubborn");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), TIGHT)));
        BackupId oldest = backupOnFourDays(world, Optional.empty()).getFirst();
        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        Files.createDirectories(engine.catalogFile().resolveSibling("deleted-backups.txt.lock"));
        Path folder = engine.zipFolder(world.id()).resolve(world.id().toString());
        Set<PosixFilePermission> writable = Files.getPosixFilePermissions(folder);
        CleanupResult result;
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            Assumptions.assumeFalse(Files.isWritable(folder), "permissions do not apply to this user");
            result = await(engine.cleanup.applyCleanup(new CleanupRequest(plan.confirmationToken(), Set.of(oldest))));
        } finally {
            Files.setPosixFilePermissions(folder, writable);
        }

        assertEquals(Set.of(oldest), result.failures().keySet());
        assertEquals(Set.of(DestinationType.GIT, DestinationType.ZIP), engine.catalog.find(oldest).orElseThrow()
                .result().destinations().stream().map(destination -> destination.destination()).collect(Collectors.toSet()));
    }

    @Test
    void theWorldListAndTheStorageScreenAgreeOnWhenToReview() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Growing");
        engine = start(withLimit(world, StoragePolicy.MAXIMUM_BUDGET_BYTES));
        engine.backupNow(world, BackupTrigger.MANUAL);
        long before = await(engine.cleanup.overview(world.id())).totalBytes();
        assertReview(world, Duration.ZERO, before, StorageForecast.State.REACHED, true);
        assertReview(world, Duration.ZERO, before + 1, StorageForecast.State.LEARNING, false);
        Duration later = Duration.ofDays(8);
        engine.clock.advance(later);
        world.write("region/r.0.1.mca", bytes(256 * 1_024, 5));
        engine.backupNow(world, BackupTrigger.MANUAL);
        StorageOverview grown = await(engine.cleanup.overview(world.id()));
        assertTrue(grown.gitBytes() > 0 && grown.zipBytes() > 0, grown.toString());
        long total = grown.totalBytes();
        long growthPerDay = (total - before) / later.toDays();

        assertReview(world, later, total, StorageForecast.State.REACHED, true);
        assertReview(world, later, total + 10 * growthPerDay, StorageForecast.State.ESTIMATED, true);
        assertReview(world, later, total + 60 * growthPerDay, StorageForecast.State.ESTIMATED, false);
    }

    @Test
    void theWorldListStillAsksForAReviewWhenGitOrTheBackupListCannotBeRead() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Unreadable");
        engine = start(withLimit(world, 1_024));
        engine.backupNow(world, BackupTrigger.MANUAL);
        Path head = engine.git.repositoryFor(world.id()).resolve("HEAD");
        Path hidden = Files.move(head, root.resolve("HEAD"));

        assertThrows(ExecutionException.class, () -> await(engine.cleanup.overview(world.id())));
        assertTrue(await(engine.cleanup.claimReviewNotice(world.id())));

        Files.move(hidden, head);
        await(engine.cleanup.overview(world.id()));
        Files.writeString(engine.catalogFile(), "{\"schemaVersion\": 99, \"records\": []}");
        assertThrows(ExecutionException.class, () -> await(engine.cleanup.overview(world.id())));
        assertTrue(await(engine.cleanup.claimReviewNotice(world.id())));
    }

    @Test
    void theStorageScreenOpensWhileObjectFoldersDisappear() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Busy");
        engine = start(withLimit(world, StoragePolicy.MAXIMUM_BUDGET_BYTES));
        engine.backupNow(world, BackupTrigger.MANUAL);
        long bytes = await(engine.cleanup.overview(world.id())).gitBytes();
        Path objects = engine.git.repositoryFor(world.id()).resolve("lfs/objects");
        AtomicBoolean opened = new AtomicBoolean();
        CompletableFuture<Void> deletes = CompletableFuture.runAsync(() -> {
            while (!opened.get()) {
                removeNewFolders(objects);
            }
        });
        try {
            for (int time = 0; time < 100; time++) {
                assertEquals(bytes, await(engine.cleanup.overview(world.id())).gitBytes());
            }
        } finally {
            opened.set(true);
            deletes.get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    void aGitFolderThatCannotBeReadFailsTheStorageScreenInsteadOfLookingSmaller() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Locked");
        engine = start(withLimit(world, StoragePolicy.MAXIMUM_BUDGET_BYTES));
        engine.backupNow(world, BackupTrigger.MANUAL);
        long bytes = await(engine.cleanup.overview(world.id())).gitBytes();
        Path repository = engine.git.repositoryFor(world.id());
        Path objects = repository.resolve("lfs/objects");
        // Windows opens what is inside a folder that it may not list.
        List<Path> folders = OS.WINDOWS.isCurrentOs() ? List.of(objects) : List.of(objects, repository.getParent());

        for (Path folder : folders) {
            try (AutoCloseable _ = unreadable(folder)) {
                Assumptions.assumeFalse(Files.isReadable(folder), "this user can read every folder");
                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> await(engine.cleanup.overview(world.id())));
                assertInstanceOf(AccessDeniedException.class, failure.getCause());
            }
        }

        assertEquals(bytes, await(engine.cleanup.overview(world.id())).gitBytes());
    }

    /** Close it to make the folder readable again. */
    private static AutoCloseable unreadable(Path folder) throws IOException {
        AclFileAttributeView windows = Files.getFileAttributeView(folder, AclFileAttributeView.class);
        if (windows == null) {
            Set<PosixFilePermission> before = Files.getPosixFilePermissions(folder);
            Files.setPosixFilePermissions(folder, Set.of());
            return () -> Files.setPosixFilePermissions(folder, before);
        }
        List<AclEntry> before = windows.getAcl();
        List<AclEntry> denied = new ArrayList<>(before);
        denied.addFirst(AclEntry.newBuilder()
                .setType(AclEntryType.DENY)
                .setPrincipal(windows.getOwner())
                .setPermissions(AclEntryPermission.LIST_DIRECTORY)
                .build());
        windows.setAcl(denied);
        return () -> windows.setAcl(before);
    }

    private static void removeNewFolders(Path objects) {
        try {
            for (int folder = 0; folder < 100; folder++) {
                Files.createDirectory(objects.resolve("gone" + folder));
            }
            for (int folder = 0; folder < 100; folder++) {
                Files.delete(objects.resolve("gone" + folder));
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private void assertReview(TestWorld world, Duration sinceFirstBackup, long limit, StorageForecast.State state,
            boolean review) throws Exception {
        engine.close();
        engine = start(withLimit(world, limit));
        engine.clock.advance(sinceFirstBackup);
        boolean notice = await(engine.cleanup.claimReviewNotice(world.id()));
        StorageOverview screen = await(engine.cleanup.overview(world.id()));
        assertEquals(state, screen.forecast().state(), screen.toString());
        assertEquals(review, screen.cleanupReviewRecommended(), screen.toString());
        assertEquals(review, notice, screen.toString());
    }

    private static WorldArchiveConfig withLimit(TestWorld world, long bytes) {
        return Engine.defaultConfig(Engine.world(
                world.id(), world.path(), Optional.empty(), new StoragePolicy(bytes, 1, 0, 0)));
    }

    @Test
    void theLastLocalZipGoesOnlyWhenTheCopyOnTheRemoteIsCompleteNow() throws Exception {
        Path remote = GitCli.bareRepository(root.resolve("remote.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Evicted");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), TIGHT)));
        List<BackupId> zipOnly = new ArrayList<>();
        List<Map<String, byte[]>> files = new ArrayList<>();
        for (int day = 0; day < 3; day++) {
            world.write("level.dat", bytes(4_096, 100 + day));
            files.add(world.files());
            zipOnly.add(verifiedBackup(world));
            CleanupResult evicted = cleanUp(world, Set.of(zipOnly.getLast()));
            assertTrue(evicted.failures().isEmpty(), evicted.failures().toString());
            engine.clock.advance(Duration.ofDays(1));
        }
        BackupId complete = zipOnly.get(0);
        BackupId withoutBranch = zipOnly.get(1);
        BackupId withoutObjects = zipOnly.get(2);
        world.write("level.dat", bytes(4_096, 103));
        BackupId newest = verifiedBackup(world);
        GitCli.git(remote, "update-ref", "-d", GitCli.remoteBranch(remote, withoutBranch));
        Files.delete(GitCli.lfsObject(remote, files.get(2).get("level.dat")));
        // Every backup shares this one, so the newest backup's local copy must not hide that the remote lost it.
        Files.delete(GitCli.lfsObject(remote, files.get(0).get("region/r.0.0.mca")));
        List<BackupRecord> before = List.of(
                engine.catalog.find(withoutBranch).orElseThrow(), engine.catalog.find(withoutObjects).orElseThrow());

        CleanupResult result = cleanUp(world, Set.of(complete, withoutBranch, withoutObjects, newest));

        assertEquals(Set.of(withoutBranch, withoutObjects), result.failures().keySet(), result.failures().toString());
        assertEquals(before, List.of(
                engine.catalog.find(withoutBranch).orElseThrow(), engine.catalog.find(withoutObjects).orElseThrow()));
        assertEquals(3, zipArchives(world));
        assertEquals(List.of(), await(engine.git.listSnapshots(Optional.of(world.id()))),
                "what was downloaded for the check does not stay");
        for (int day = 0; day < 3; day++) {
            assertSameFiles(files.get(day), restored(zipOnly.get(day), "Evicted " + day));
        }
        assertEquals(List.of(DestinationType.GIT), engine.catalog.find(complete).orElseThrow()
                .result().destinations().stream().map(destination -> destination.destination()).toList());
    }

    @Test
    void theRemoteCopyIsCheckedEvenWhenTheLocalGitFolderWasRemoved() throws Exception {
        Path remote = GitCli.bareRepository(root.resolve("remote.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Folderless");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), TIGHT)));
        Map<String, byte[]> files = world.files();
        BackupId zipOnly = verifiedBackup(world);
        engine.clock.advance(Duration.ofDays(1));
        world.write("level.dat", bytes(4_096, 101));
        verifiedBackup(world);
        FileSystemSafety.deleteContents(engine.git.repositoryFor(world.id()));
        Files.delete(engine.git.repositoryFor(world.id()));

        CleanupResult result = cleanUp(world, Set.of(zipOnly));

        assertTrue(result.failures().isEmpty(), result.failures().toString());
        assertEquals(1, zipArchives(world));
        assertSameFiles(files, restored(zipOnly, "Folderless first"));
    }

    @Test
    void aRemoteThatLostItsLargeFilesGetsThemBackBeforeTheLocalCopiesGo() throws Exception {
        Path remote = GitCli.bareRepository(root.resolve("remote.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Hollow");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), TIGHT)));
        Map<String, byte[]> oldest = world.files();
        List<BackupId> days = backupOnFourDays(world, Optional.empty());
        FileSystemSafety.deleteContents(remote.resolve("lfs"));

        CleanupResult result = cleanUp(world, Set.of(days.getFirst()));

        assertTrue(result.failures().isEmpty(), result.failures().toString());
        assertEquals(3, zipArchives(world));
        assertEquals(3, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
        assertSameFiles(oldest, restored(days.getFirst(), "Hollow first"));
    }

    @Test
    void aRemoteThatRefusesTheMissingLargeFilesKeepsEveryLocalCopy() throws Exception {
        Path remote = GitCli.bareRepository(root.resolve("remote.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Refused");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), TIGHT)));
        List<BackupId> days = backupOnFourDays(world, Optional.empty());
        BackupRecord oldest = engine.catalog.find(days.getFirst()).orElseThrow();
        FileSystemSafety.deleteContents(remote.resolve("lfs"));
        Files.delete(remote.resolve("lfs"));
        Files.writeString(remote.resolve("lfs"), "nothing can be stored here");

        CleanupResult result = cleanUp(world, Set.of(days.getFirst()));

        assertEquals(Set.of(days.getFirst()), result.failures().keySet());
        assertEquals(oldest, engine.catalog.find(days.getFirst()).orElseThrow());
        assertEquals(4, zipArchives(world));
        assertEquals(4, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
    }

    private BackupId verifiedBackup(TestWorld world) throws Exception {
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        await(engine.recovery.verifyBackup(backupId, ProgressListener.NO_OP));
        return backupId;
    }

    /** None of the selected backups may be announced as losing its last copy. */
    private CleanupResult cleanUp(TestWorld world, Set<BackupId> selected) throws Exception {
        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        assertTrue(plan.items().stream().noneMatch(item ->
                selected.contains(item.backupId()) && item.removesRestorePoint()), plan.items().toString());
        return await(engine.cleanup.applyCleanup(new CleanupRequest(plan.confirmationToken(), selected)));
    }

    private Path restored(BackupId backupId, String name) throws Exception {
        return await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(backupId, engine.saves, name), ProgressListener.NO_OP)).restoredWorldDirectory();
    }

    private List<BackupId> backupOnFourDays(TestWorld world, Optional<String> firstLabel) throws Exception {
        List<BackupId> backups = new ArrayList<>();
        for (int day = 0; day < 4; day++) {
            if (day > 0) {
                engine.clock.advance(Duration.ofDays(1));
                world.write("level.dat", bytes(4_096, 100 + day));
            }
            Optional<String> label = day == 0 ? firstLabel : Optional.empty();
            backups.add(await(engine.backup(world, BackupTrigger.MANUAL, label)).backupId());
        }
        await(engine.recovery.verifyBackup(backups.getLast(), ProgressListener.NO_OP));
        return backups;
    }

    private Path archiveOf(TestWorld world, BackupId backupId) throws Exception {
        try (Stream<Path> files = Files.walk(engine.zipFolder(world.id()))) {
            return files.filter(path -> path.getFileName().toString().endsWith(backupId + ".zip"))
                    .findFirst()
                    .orElseThrow();
        }
    }

    private long zipArchives(TestWorld world) throws Exception {
        try (Stream<Path> files = Files.walk(engine.zipFolder(world.id()))) {
            return files.filter(path -> path.getFileName().toString().endsWith(".zip")).count();
        }
    }

    private Set<BackupId> backupIds(TestWorld world) throws Exception {
        return Set.copyOf(engine.records(world.id()).stream()
                .map(record -> record.manifest().backupId())
                .toList());
    }

    private Engine start(WorldArchiveConfig config) {
        return new Engine(
                root,
                new Engine.TestClock(Instant.parse("2026-09-01T12:00:00Z")),
                config,
                SourceCaptureObserver.NONE);
    }
}
