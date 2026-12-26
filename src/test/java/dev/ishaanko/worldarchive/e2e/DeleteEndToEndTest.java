package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.TestWorld.bytes;
import static dev.ishaanko.worldarchive.e2e.TestWorld.deleteTree;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.DeleteBackupRequest;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.importing.ImportSummary;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.storage.git.GitSnapshot;
import dev.ishaanko.worldarchive.ui.model.BackupRow;
import dev.ishaanko.worldarchive.ui.model.DeleteBatchSummary;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DeleteEndToEndTest {
    private static final Map<String, String> AUTHOR = Map.of(
            "GIT_AUTHOR_NAME", "Someone", "GIT_AUTHOR_EMAIL", "someone@localhost",
            "GIT_COMMITTER_NAME", "WorldArchive", "GIT_COMMITTER_EMAIL", "worldarchive@localhost");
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
    void deleteRemovesTheLocalCopiesAndTheRemoteCopy() throws Exception {
        Path remote = bareRepository("remote.git");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Synced");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        BackupResult created = engine.backupNow(world, BackupTrigger.MANUAL);
        assertEquals(BackupStatus.SUCCESS, created.status());
        assertEquals(SyncStatus.SYNCED, destination(created, DestinationType.GIT).syncStatus());
        List<String> remoteRefs = refs(remote);
        assertFalse(remoteRefs.isEmpty());

        BackupResult deleted = delete(created.backupId());

        assertEquals(BackupStatus.SUCCESS, deleted.status());
        assertTrue(engine.records(world.id()).isEmpty());
        assertTrue(archives(engine.zipFolder(world.id())).isEmpty());
        assertTrue(snapshotRefs(remote, created.backupId()).isEmpty(), refs(remote).toString());
    }

    @Test
    void aRemoteThatRefusesTheDeleteFailsTheDeleteAndKeepsTheBackupListed() throws Exception {
        Path remote = bareRepository("refusing.git");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Refused");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        BackupResult created = engine.backupNow(world, BackupTrigger.MANUAL);
        git(remote, "config", "receive.denyDeletes", "true");
        List<String> exposed = snapshotRefs(remote, created.backupId()).stream()
                .filter(ref -> !ref.equals("refs/heads/main"))
                .toList();
        assertFalse(exposed.isEmpty());
        String before = git(remote, "for-each-ref", "--format=%(refname) %(objectname)");

        BackupResult deleted = delete(created.backupId());

        assertNotEquals(BackupStatus.SUCCESS, deleted.status());
        assertEquals(DestinationStatus.FAILED, destination(deleted, DestinationType.GIT).status());
        assertEquals(before, git(remote, "for-each-ref", "--format=%(refname) %(objectname)"));
        List<BackupRecord> records = engine.records(world.id());
        assertEquals(1, records.size());
        assertTrue(records.getFirst().result().destinations().stream()
                .anyMatch(result -> result.destination() == DestinationType.GIT));
        assertEquals(DestinationStatus.SUCCESS, destination(deleted, DestinationType.ZIP).status());
        assertTrue(archives(engine.zipFolder(world.id())).isEmpty());
        DeleteBatchSummary batch = DeleteBatchSummary.from(List.of(deleted), List.of(BackupRow.from(records.getFirst())));
        assertEquals(BackupStatus.PARTIAL_SUCCESS, batch.status(), batch.toString());
        assertEquals(0, batch.deleted());
        assertEquals(1, batch.details().size());
        assertEquals(DestinationType.GIT, batch.details().getFirst().copy());
        assertEquals(Optional.of(DestinationType.ZIP), batch.details().getFirst().removed());
    }

    @Test
    void aConfirmationForABackupThatChangedDeletesNothing() throws Exception {
        engine = start(Engine.defaultConfig());
        TestWorld world = TestWorld.create(engine, "Confirmed");
        List<BackupId> backups = backups(world, 2);
        BackupId first = backups.getFirst();
        BackupRecord listed = engine.catalog.find(first).orElseThrow();
        // The list the player confirmed from showed only the ZIP copy; the catalog now also lists Git.
        DeleteBackupRequest stale = new DeleteBackupRequest(
                world.id(), first, List.of(destination(listed.result(), DestinationType.ZIP)));

        BackupResult refused = await(engine.recovery.deleteBackups(List.of(stale), ProgressListener.NO_OP)).getFirst();

        assertEquals(BackupStatus.FAILED, refused.status());
        String reason = destination(refused, DestinationType.ZIP).message().orElseThrow();
        assertTrue(reason.contains("changed after you confirmed"), reason);
        assertEquals(listed, engine.catalog.find(first).orElseThrow());
        assertEquals(4, archives(engine.zipFolder(world.id())).size());

        DeleteBackupRequest confirmed = engine.confirmedDelete(first);
        assertEquals(BackupStatus.SUCCESS, await(engine.recovery.deleteBackups(
                List.of(confirmed), ProgressListener.NO_OP)).getFirst().status());
        BackupResult again = await(engine.recovery.deleteBackups(List.of(confirmed), ProgressListener.NO_OP)).getFirst();

        assertEquals(BackupStatus.FAILED, again.status());
        assertEquals(List.of(backups.getLast()), backupIds(engine.records(world.id())));
        assertEquals(1, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
    }

    // The prompt named no remote copy, because the upload had not happened yet.
    @Test
    void aConfirmationMadeBeforeASyncDoesNotDeleteTheRemoteCopy() throws Exception {
        Path remote = bareRepository("pending.git");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Pending");
        engine = start(Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        Path away = Files.move(remote, root.resolve("remote-away.git"));
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        assertEquals(SyncStatus.PENDING, destination(engine.catalog.find(backupId).orElseThrow().result(),
                DestinationType.GIT).syncStatus());
        DeleteBackupRequest confirmed = request(backupId);
        Files.move(away, remote);
        BackupResult synced = await(engine.recovery.syncBackup(backupId, ProgressListener.NO_OP));
        assertEquals(SyncStatus.SYNCED, destination(synced, DestinationType.GIT).syncStatus(), synced.toString());

        BackupResult refused = await(engine.recovery.deleteBackups(List.of(confirmed), ProgressListener.NO_OP)).getFirst();

        assertEquals(BackupStatus.FAILED, refused.status(), refused.toString());
        String reason = destination(refused, DestinationType.GIT).message().orElseThrow();
        assertTrue(reason.contains("changed after you confirmed"), reason);
        assertFalse(snapshotRefs(remote, backupId).isEmpty(), "the remote copy the player never saw is kept");
        assertTrue(engine.catalog.find(backupId).isPresent());
    }

    @Test
    void batchDeleteRemovesExactlyTheChosenBackupsAcrossWorlds() throws Exception {
        engine = start(Engine.defaultConfig());
        TestWorld north = TestWorld.create(engine, "North");
        TestWorld south = TestWorld.create(engine, "South");
        BackupId northOld = engine.backupNow(north, BackupTrigger.MANUAL).backupId();
        BackupId southOld = engine.backupNow(south, BackupTrigger.MANUAL).backupId();
        engine.clock.advance(Duration.ofMinutes(1));
        north.write("level.dat", bytes(4_096, 31));
        south.write("level.dat", bytes(4_096, 32));
        BackupId northNew = engine.backupNow(north, BackupTrigger.MANUAL).backupId();
        BackupId southNew = engine.backupNow(south, BackupTrigger.MANUAL).backupId();

        List<DeleteBackupRequest> requests = List.of(request(northOld), request(northNew), request(southOld));
        List<BackupResult> results = await(engine.recovery.deleteBackups(requests, ProgressListener.NO_OP));

        assertEquals(List.of(northOld, northNew, southOld), results.stream().map(BackupResult::backupId).toList());
        assertTrue(results.stream().allMatch(result -> result.status() == BackupStatus.SUCCESS));
        assertTrue(engine.records(north.id()).isEmpty());
        assertEquals(List.of(southNew), engine.records(south.id()).stream()
                .map(record -> record.manifest().backupId())
                .toList());
        List<Path> remaining = archives(engine.zipFolder(north.id()));
        assertEquals(2, remaining.size(), remaining.toString());
        assertTrue(remaining.stream().allMatch(file -> file.getFileName().toString().contains(southNew.toString())));
    }

    @Test
    void aBatchDeleteWhileTheRemoteIsUnreachableKeepsEveryGitCopyAndARetryFinishes() throws Exception {
        Path remote = bareRepository("travelling.git");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Travelling");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        List<BackupId> backups = backups(world, 3);
        Path unplugged = Files.move(remote, root.resolve("unplugged.git"));

        List<BackupResult> refused = await(engine.recovery.deleteBackups(requests(backups), ProgressListener.NO_OP));

        for (BackupResult result : refused) {
            assertEquals(BackupStatus.PARTIAL_SUCCESS, result.status());
            assertEquals(DestinationStatus.SUCCESS, destination(result, DestinationType.ZIP).status());
            String reason = destination(result, DestinationType.GIT).message().orElseThrow();
            assertTrue(reason.contains("could not be reached"), reason);
        }
        assertEquals(3, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
        assertTrue(engine.records(world.id()).stream().allMatch(record -> record.result().destinations().stream()
                .map(DestinationResult::destination).toList().equals(List.of(DestinationType.GIT))));
        assertTrue(archives(engine.zipFolder(world.id())).isEmpty());
        Files.move(unplugged, remote);

        List<BackupResult> retried = await(engine.recovery.deleteBackups(requests(backups), ProgressListener.NO_OP));

        assertTrue(retried.stream().allMatch(result -> result.status() == BackupStatus.SUCCESS), retried.toString());
        assertTrue(engine.records(world.id()).isEmpty());
        for (BackupId backupId : backups) {
            assertTrue(snapshotRefs(remote, backupId).isEmpty(), refs(remote).toString());
        }
    }

    @Test
    void aBatchDeleteReportsEachBackupHonestlyWhenOneWorldsZipFolderIsReadOnly() throws Exception {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        engine = start(Engine.onlyDestination(DestinationType.ZIP));
        TestWorld north = TestWorld.create(engine, "North");
        TestWorld south = TestWorld.create(engine, "South");
        Map<String, byte[]> southFiles = south.files();
        BackupId northOld = engine.backupNow(north, BackupTrigger.MANUAL).backupId();
        BackupId southOnly = engine.backupNow(south, BackupTrigger.MANUAL).backupId();
        engine.clock.advance(Duration.ofMinutes(1));
        north.write("level.dat", bytes(4_096, 33));
        BackupId northNew = engine.backupNow(north, BackupTrigger.MANUAL).backupId();
        Path southFolder = engine.zipFolder(south.id()).resolve(south.id().toString());
        Set<PosixFilePermission> writable = Files.getPosixFilePermissions(southFolder);
        List<BackupResult> results;
        Files.setPosixFilePermissions(southFolder, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            Assumptions.assumeFalse(Files.isWritable(southFolder), "permissions do not apply to this user");
            results = await(engine.recovery.deleteBackups(
                    requests(List.of(northOld, southOnly, northNew)), ProgressListener.NO_OP));
        } finally {
            Files.setPosixFilePermissions(southFolder, writable);
        }

        assertEquals(List.of(BackupStatus.SUCCESS, BackupStatus.FAILED, BackupStatus.SUCCESS),
                results.stream().map(BackupResult::status).toList());
        String reason = destination(results.get(1), DestinationType.ZIP).message().orElseThrow();
        assertTrue(reason.contains("could not be deleted"), reason);
        assertTrue(engine.records(north.id()).isEmpty());
        assertEquals(List.of(southOnly), backupIds(engine.records(south.id())));
        TestWorld.assertSameFiles(southFiles, await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(southOnly, engine.saves, "South kept"), ProgressListener.NO_OP))
                .restoredWorldDirectory());
    }

    @Test
    void aWorldWhoseBackupListCannotBeSavedFailsOnlyItsOwnBackupsAndTheBatchGoesOn() throws Exception {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        engine = start(Engine.onlyDestination(DestinationType.ZIP));
        TestWorld north = TestWorld.create(engine, "North");
        TestWorld south = TestWorld.create(engine, "South");
        Map<String, byte[]> southFiles = south.files();
        BackupId northBackup = engine.backupNow(north, BackupTrigger.MANUAL).backupId();
        BackupId southBackup = engine.backupNow(south, BackupTrigger.MANUAL).backupId();
        Set<PosixFilePermission> writable = Files.getPosixFilePermissions(engine.storage);
        List<BackupResult> results;
        try {
            results = await(engine.recovery.deleteBackups(requests(List.of(northBackup, southBackup)), readOnlyWhen(
                    engine.storage,
                    progress -> progress.worldId().equals(south.id()) && progress.phase() == OperationPhase.PREPARING)));
            Assumptions.assumeFalse(Files.isWritable(engine.storage), "permissions do not apply to this user");
        } finally {
            Files.setPosixFilePermissions(engine.storage, writable);
        }

        assertEquals(List.of(BackupStatus.SUCCESS, BackupStatus.FAILED),
                results.stream().map(BackupResult::status).toList());
        String reason = destination(results.get(1), DestinationType.ZIP).message().orElseThrow();
        assertTrue(reason.startsWith("Nothing of this backup was deleted"), reason);
        assertTrue(engine.records(north.id()).isEmpty());
        assertEquals(List.of(southBackup), backupIds(engine.records(south.id())));
        TestWorld.assertSameFiles(southFiles, await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(southBackup, engine.saves, "South kept"), ProgressListener.NO_OP))
                .restoredWorldDirectory());
    }

    @Test
    void copiesDeletedWhileTheBackupListCannotBeSavedAreReportedAndTheNextDeleteFinishes() throws Exception {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        engine = start(Engine.onlyDestination(DestinationType.ZIP));
        TestWorld world = TestWorld.create(engine, "World");
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        Set<PosixFilePermission> writable = Files.getPosixFilePermissions(engine.storage);
        BackupResult result;
        try {
            result = engine.delete(backupId,
                    readOnlyWhen(engine.storage, progress -> progress.phase() == OperationPhase.WRITING));
            Assumptions.assumeFalse(Files.isWritable(engine.storage), "permissions do not apply to this user");
        } finally {
            Files.setPosixFilePermissions(engine.storage, writable);
        }

        assertEquals(BackupStatus.FAILED, result.status());
        String reason = destination(result, DestinationType.ZIP).message().orElseThrow();
        assertTrue(reason.startsWith("Deleted, but the backup list could not be saved"), reason);
        assertEquals(List.of(backupId), backupIds(engine.records(world.id())));
        assertTrue(archives(engine.zipFolder(world.id())).isEmpty());
        assertEquals(BackupStatus.SKIPPED, delete(backupId).status(), "the first delete already removed the archive");
        assertTrue(engine.records(world.id()).isEmpty());
    }

    @Test
    void aDeletedBackupStaysGoneAfterARestartEvenWhenACrashLeftItsArchiveBehind() throws Exception {
        engine = start(Engine.defaultConfig());
        TestWorld world = TestWorld.create(engine, "Gone");
        List<BackupId> backups = backups(world, 2);
        Path archive = archives(engine.zipFolder(world.id())).stream()
                .filter(file -> file.toString().endsWith(backups.getFirst() + ".zip"))
                .findFirst()
                .orElseThrow();
        byte[] leftover = Files.readAllBytes(archive);
        assertEquals(BackupStatus.SUCCESS, delete(backups.getFirst()).status());
        Files.write(archive, leftover);
        engine.close();

        engine = start(Engine.defaultConfig());
        ImportSummary rebuilt = await(engine.imports.rebuildLocal());

        assertEquals(0, rebuilt.added());
        assertEquals(List.of(backups.getLast()), backupIds(engine.records(world.id())));
        assertEquals(List.of(backups.getLast()), await(engine.git.listSnapshots(Optional.of(world.id()))).stream()
                .map(snapshot -> snapshot.backupId())
                .toList());
    }

    @Test
    void deletingWhileTheGitFolderIsUnpluggedFailsAndCreatesNothing() throws Exception {
        Path drive = Files.createDirectories(root.resolve("usb"));
        Path gitFolder = Files.createDirectories(drive.resolve("Git backups"));
        WorldArchiveConfig gitOnly = Engine.onlyDestination(DestinationType.GIT);
        engine = start(gitOnly.withGit(gitOnly.git().withRepository(Optional.of(gitFolder))));
        TestWorld world = TestWorld.create(engine, "Travelling");
        BackupId backupId = backups(world, 1).getFirst();
        Path unplugged = Files.move(drive, root.resolve("unplugged-drive"));

        BackupResult refused = delete(backupId);

        assertEquals(BackupStatus.FAILED, refused.status(), refused.toString());
        String reason = destination(refused, DestinationType.GIT).message().orElseThrow();
        assertTrue(reason.contains("cannot be reached"), reason);
        assertFalse(Files.exists(drive), "nothing was created where the drive was");
        Files.move(unplugged, drive);
        assertEquals(1, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
        assertEquals(BackupStatus.SUCCESS, delete(backupId).status());
    }

    @Test
    void aRepositoryRemovedByHandFromTheDefaultFolderIsStillDeletedEverywhere() throws Exception {
        Path remote = bareRepository("kept-remote.git");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Tidied");
        engine = start(Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        BackupId backupId = backups(world, 1).getFirst();
        assertFalse(snapshotRefs(remote, backupId).isEmpty());
        deleteTree(engine.git.repositoryFor(world.id()));

        BackupResult deleted = delete(backupId);

        assertEquals(BackupStatus.SUCCESS, deleted.status(), deleted.toString());
        assertEquals(List.of(), backupIds(engine.records(world.id())));
        assertEquals(List.of(), snapshotRefs(remote, backupId));
    }

    @Test
    void aZipFolderRemovedByHandFromTheDefaultFolderLetsItsBackupsBeDeleted() throws Exception {
        engine = start(Engine.onlyDestination(DestinationType.ZIP));
        TestWorld world = TestWorld.create(engine, "Tidied");
        BackupId backupId = backups(world, 1).getFirst();
        Path worldFolder = engine.zipFolder(world.id()).resolve(world.id().toString());
        assertTrue(Files.isDirectory(worldFolder));
        deleteTree(worldFolder);

        BackupResult deleted = delete(backupId);

        assertEquals(BackupStatus.SKIPPED, deleted.status(), deleted.toString());
        assertEquals(List.of(), backupIds(engine.records(world.id())));
        assertFalse(Files.exists(worldFolder), "nothing was created in place of the removed folder");
    }

    @Test
    void aDeletedBackupsArchiveOnADriveThatWasAwayAtARestartIsNotListedAgain() throws Exception {
        Path drive = Files.createDirectories(root.resolve("usb"));
        Path zips = Files.createDirectories(drive.resolve("Backups"));
        WorldArchiveConfig zipOnly = Engine.onlyDestination(DestinationType.ZIP);
        WorldArchiveConfig config = zipOnly.withZip(zipOnly.zip().withDestination(Optional.of(zips)));
        engine = start(config);
        TestWorld world = TestWorld.create(engine, "Travelling");
        BackupId backupId = backups(world, 1).getFirst();
        Path archive = archives(zips).stream().filter(file -> file.toString().endsWith(".zip")).findFirst().orElseThrow();
        byte[] leftover = Files.readAllBytes(archive);
        assertEquals(BackupStatus.SUCCESS, delete(backupId).status());
        Files.write(archive, leftover);
        engine.close();
        Path unplugged = Files.move(drive, root.resolve("unplugged"));
        engine = start(config);
        await(engine.imports.rebuildLocal());
        engine.close();
        Files.move(unplugged, drive);

        engine = start(config);
        await(engine.imports.rebuildLocal());

        assertEquals(List.of(), backupIds(engine.records(world.id())));
    }

    /** A rebuilt list does not know which backups the remote has. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deletingARebuiltBackupAfterItsRemoteChangedNamesThePossibleCopyThere(boolean replaced) throws Exception {
        Path remote = bareRepository("rebuilt.git");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Rebuilt");
        WorldArchiveConfig config = Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults()));
        engine = start(config);
        BackupId backupId = backups(world, 1).getFirst();
        engine.close();
        Files.writeString(engine.catalogFile(), "not-json");
        engine = start(config);
        await(engine.imports.rebuildLocal());
        engine.close();
        Optional<String> now = replaced ? Optional.of(bareRepository("next.git").toString()) : Optional.empty();
        engine = start(Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), now, StoragePolicy.defaults())));

        DestinationResult deleted = destination(engine.delete(backupId, ProgressListener.NO_OP), DestinationType.GIT);

        assertEquals(DestinationStatus.SUCCESS, deleted.status());
        assertTrue(deleted.message().orElseThrow().contains(
                replaced ? "uploaded to another address before" : "uploaded before"), deleted.toString());
    }

    @Test
    void aSyncedBackupWhoseOnlyCopyIsOnARemoteThatLeftTheSettingsStaysListed() throws Exception {
        Path remote = bareRepository("former.git");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Moved");
        engine = start(Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        List<BackupId> backups = backups(world, 2);
        BackupId withLocalCopy = backups.getFirst();
        BackupId remoteOnly = backups.getLast();
        assertTrue(await(engine.git.deleteLocalSnapshot(world.id(), remoteOnly)), "cleanup left only the remote copy");
        engine.close();
        engine = start(Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.empty(), StoragePolicy.defaults())));

        List<BackupResult> results = await(engine.recovery.deleteBackups(
                requests(List.of(withLocalCopy, remoteOnly)), ProgressListener.NO_OP));

        DestinationResult deletedHere = destination(results.getFirst(), DestinationType.GIT);
        assertEquals(DestinationStatus.SUCCESS, deletedHere.status());
        assertTrue(deletedHere.message().orElseThrow().contains("was not deleted there"), deletedHere.toString());
        DestinationResult kept = destination(results.getLast(), DestinationType.GIT);
        assertEquals(DestinationStatus.FAILED, kept.status());
        assertTrue(kept.message().orElseThrow().contains("Add the remote again"), kept.toString());
        assertEquals(List.of(remoteOnly), backupIds(engine.records(world.id())));
        assertFalse(snapshotRefs(remote, withLocalCopy).isEmpty());
        assertFalse(snapshotRefs(remote, remoteOnly).isEmpty());
    }

    // A conversion gives a backup a new commit; a protected main then stays on the old one after a sync.
    @Test
    void aProtectedMainThatShowsAnOlderFormOfTheBackupFailsTheDeleteUntilItCanMove() throws Exception {
        Path remote = bareRepository("protected-main.git");
        Path protection = protectMain(remote);
        TestWorld world = TestWorld.create(root.resolve("saves"), "Converted");
        engine = start(Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        BackupId backupId = backups(world, 1).getFirst();
        String oldForm = git(remote, "rev-parse", "refs/heads/main");
        rewriteCommit(engine.git.repositoryFor(world.id()), GitSnapshot.refName(world.id(), backupId));
        BackupResult synced = await(engine.recovery.syncBackup(backupId, ProgressListener.NO_OP));
        assertEquals(SyncStatus.SYNCED, destination(synced, DestinationType.GIT).syncStatus(), synced.toString());
        String before = git(remote, "for-each-ref", "--format=%(refname) %(objectname)");
        assertEquals(2, before.lines().map(line -> line.substring(line.indexOf(' '))).distinct().count(), before);
        assertEquals(oldForm, git(remote, "rev-parse", "refs/heads/main"));

        BackupResult refused = delete(backupId);

        assertEquals(BackupStatus.FAILED, refused.status(), refused.toString());
        assertEquals(before, git(remote, "for-each-ref", "--format=%(refname) %(objectname)"));
        assertEquals(List.of(backupId), backupIds(engine.records(world.id())));
        assertEquals(1, await(engine.git.listSnapshots(Optional.of(world.id()))).size());

        git(remote, "update-ref", "-d", GitCli.remoteBranch(remote, backupId));
        assertEquals(BackupStatus.FAILED, delete(backupId).status(), "main alone still shows the backup");

        Files.delete(protection);
        BackupResult deleted = delete(backupId);

        assertEquals(BackupStatus.SUCCESS, deleted.status(), deleted.toString());
        assertEquals(List.of(), snapshotRefs(remote, backupId));
    }

    @Test
    void aProtectedMainThatShowsNoBackupStaysAndDoesNotStopADelete() throws Exception {
        Path remote = bareRepository("own-main.git");
        String tree = GitCli.git(remote, new byte[0], Map.of(), "mktree").strip();
        byte[] message = "My notes\n".getBytes(StandardCharsets.UTF_8);
        String own = GitCli.git(remote, message, AUTHOR, "commit-tree", tree).strip();
        git(remote, "update-ref", "refs/heads/main", own);
        protectMain(remote);
        TestWorld world = TestWorld.create(root.resolve("saves"), "Unrelated");
        engine = start(Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        BackupId backupId = backups(world, 1).getFirst();
        assertFalse(snapshotRefs(remote, backupId).isEmpty());

        BackupResult deleted = delete(backupId);

        assertEquals(BackupStatus.SUCCESS, deleted.status(), deleted.toString());
        assertEquals(List.of("refs/heads/main"), refs(remote));
        assertEquals(own, git(remote, "rev-parse", "refs/heads/main").strip());
    }

    /** Somebody added a commit to the newest backup on the remote's main, or changed that backup's own commit. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBackupThatAForeignCommitOnMainIsBuiltOnIsNotDeletedUntilMainIsGone(boolean amended) throws Exception {
        Path remote = bareRepository("shared-main.git");
        TestWorld world = TestWorld.create(root.resolve("saves"), "Shared");
        engine = start(Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        List<BackupId> made = backups(world, 2);
        BackupId builtOn = made.getLast();
        Map<String, String> someone = new HashMap<>(AUTHOR);
        someone.putAll(Map.of("GIT_COMMITTER_NAME", "Someone", "GIT_COMMITTER_EMAIL", "someone@localhost"));
        String object = git(remote, "cat-file", "commit", "main");
        String foreign = amended
                ? GitCli.git(remote, object.substring(object.indexOf("\n\n") + 2).getBytes(StandardCharsets.UTF_8),
                        someone, "commit-tree", "main^{tree}").strip()
                : GitCli.git(remote, "My notes\n".getBytes(StandardCharsets.UTF_8),
                        someone, "commit-tree", "main^{tree}", "-p", "main").strip();
        git(remote, "update-ref", "refs/heads/main", foreign);

        List<BackupResult> results =
                await(engine.recovery.deleteBackups(requests(made), ProgressListener.NO_OP));

        assertEquals(BackupStatus.SUCCESS, results.getFirst().status(), results.toString());
        assertEquals(BackupStatus.FAILED, results.getLast().status(), results.toString());
        String reason = destination(results.getLast(), DestinationType.GIT).message().orElseThrow();
        assertTrue(reason.contains("delete main on the remote"), reason);
        assertTrue(reason.length() <= 160, "the delete screen cuts the rest off");
        assertEquals(List.of(builtOn), backupIds(engine.records(world.id())));
        assertEquals(1, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
        assertFalse(snapshotRefs(remote, builtOn).isEmpty());
        assertEquals(foreign, git(remote, "rev-parse", "refs/heads/main").strip());

        git(remote, "update-ref", "-d", "refs/heads/main");
        BackupResult deleted = delete(builtOn);

        assertEquals(BackupStatus.SUCCESS, deleted.status(), deleted.toString());
        assertEquals(List.of(), snapshotRefs(remote, builtOn));
    }

    private static Path protectMain(Path remote) throws IOException {
        Path hook = Files.createDirectories(remote.resolve("hooks")).resolve("update");
        Files.writeString(hook, """
                #!/bin/sh
                case "$1 $2" in
                "refs/heads/main 0000000000000000000000000000000000000000") exit 0 ;;
                "refs/heads/main "*) echo "main is protected" >&2; exit 1 ;;
                esac
                """);
        assertTrue(hook.toFile().setExecutable(true));
        return hook;
    }

    /** Gives the snapshot another commit with the same message and time, as a conversion does. */
    private static void rewriteCommit(Path repository, String refName) throws Exception {
        String object = git(repository, "cat-file", "commit", refName);
        byte[] message = object.substring(object.indexOf("\n\n") + 2).getBytes(StandardCharsets.UTF_8);
        Map<String, String> identity = new HashMap<>(AUTHOR);
        identity.put("GIT_COMMITTER_DATE", git(repository, "log", "-1", "--format=%ct +0000", refName).strip());
        String tree = git(repository, "rev-parse", refName + "^{tree}").strip();
        git(repository, "update-ref", refName, GitCli.git(repository, message, identity, "commit-tree", tree).strip());
    }

    private List<BackupId> backups(TestWorld world, int count) throws Exception {
        List<BackupId> backups = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            engine.clock.advance(Duration.ofMinutes(1));
            world.write("level.dat", bytes(4_096, 500 + index));
            BackupResult result = engine.backupNow(world, BackupTrigger.MANUAL);
            assertEquals(BackupStatus.SUCCESS, result.status(), result.destinations().toString());
            backups.add(result.backupId());
        }
        return backups;
    }

    private List<DeleteBackupRequest> requests(List<BackupId> backups) throws Exception {
        List<DeleteBackupRequest> requests = new ArrayList<>();
        for (BackupId backupId : backups) {
            requests.add(request(backupId));
        }
        return requests;
    }

    private static List<BackupId> backupIds(List<BackupRecord> records) {
        return records.stream().map(record -> record.manifest().backupId()).toList();
    }

    private Engine start(WorldArchiveConfig config) {
        return new Engine(
                root,
                new Engine.TestClock(Instant.parse("2026-09-01T12:00:00Z")),
                config,
                SourceCaptureObserver.NONE);
    }

    private BackupResult delete(BackupId backupId) throws Exception {
        return engine.delete(backupId, ProgressListener.NO_OP);
    }

    private DeleteBackupRequest request(BackupId backupId) throws Exception {
        return engine.confirmedDelete(backupId);
    }

    private static ProgressListener readOnlyWhen(Path folder, Predicate<OperationProgress> step) {
        return progress -> {
            if (step.test(progress)) {
                try {
                    Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-xr-xr-x"));
                } catch (IOException exception) {
                    throw new UncheckedIOException(exception);
                }
            }
        };
    }

    private static DestinationResult destination(BackupResult result, DestinationType type) {
        return result.destinations().stream()
                .filter(destination -> destination.destination() == type)
                .findFirst()
                .orElseThrow();
    }

    private Path bareRepository(String name) throws Exception {
        Path repository = root.resolve(name);
        Files.createDirectories(repository);
        git(repository, "init", "--bare", "--quiet");
        return repository;
    }

    private static List<String> snapshotRefs(Path repository, BackupId backupId) throws Exception {
        return refs(repository).stream()
                .filter(ref -> {
                    try {
                        return git(repository, "log", "-1", "--format=%B", ref).contains(backupId.toString());
                    } catch (Exception exception) {
                        throw new IllegalStateException(exception);
                    }
                })
                .toList();
    }

    private static List<String> refs(Path repository) throws Exception {
        return git(repository, "for-each-ref", "--format=%(refname)").lines()
                .filter(line -> !line.isBlank())
                .toList();
    }

    private static String git(Path repository, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "--git-dir", repository.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new IllegalStateException("git " + String.join(" ", arguments) + " failed: " + output);
        }
        return output;
    }

    private static List<Path> archives(Path folder) throws IOException {
        if (!Files.exists(folder)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(file -> file.toString().endsWith(".zip") || file.toString().endsWith(".sha256"))
                    .toList();
        }
    }
}
