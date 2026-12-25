package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.GitCli.bareRepository;
import static dev.ishaanko.worldarchive.e2e.GitCli.fileCount;
import static dev.ishaanko.worldarchive.e2e.GitCli.git;
import static dev.ishaanko.worldarchive.e2e.GitCli.gitCopy;
import static dev.ishaanko.worldarchive.e2e.GitCli.lfsObject;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteBranch;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteBranches;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteConfig;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteMain;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.TestWorld.assertSameFiles;
import static dev.ishaanko.worldarchive.e2e.TestWorld.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.DeleteBackupRequest;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.importing.ImportDisposition;
import dev.ishaanko.worldarchive.importing.ImportPreview;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.storage.git.GitSnapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Git storage through the real engine: odd world content, deletes, broken remotes, repairs and imports. */
class GitStorageEndToEndTest {
    private static final String NO_COMMIT = "0000000000000000000000000000000000000000";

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
    void aWorldWithTrickyFilesRestoresByteForByte() throws Exception {
        engine = start(root, Engine.onlyDestination(DestinationType.GIT));
        TestWorld world = TestWorld.create(engine, "Tricky");
        world.write(".gitignore", "*.dat\nregion/\n*.txt\n".getBytes(StandardCharsets.UTF_8));
        world.write(".gitattributes", "*.txt ident eol=crlf\n*.json filter=lfs\n* text\n".getBytes(StandardCharsets.UTF_8));
        world.write("notes.txt", "$Id: kept exactly$\nline one\nline two\n".getBytes(StandardCharsets.UTF_8));
        world.write("data/large.json", bytes(5 * 1_024 * 1_024, 51));
        world.write("nested/session.lock", "a nested lock is world data".getBytes(StandardCharsets.UTF_8));
        world.write("names/Cafe\u0301.txt", "a decomposed name".getBytes(StandardCharsets.UTF_8));
        world.write("names/pointer-like.txt",
                "version https://git-lfs.github.com/spec/v1 is only text here\n".getBytes(StandardCharsets.UTF_8));
        // Text that reads as an LFS pointer, as in a datapack cloned without Git LFS.
        String pointer = "version https://git-lfs.github.com/spec/v1\n"
                + "oid sha256:4d7a214614ab2935c943f9e0ff69d22eadbb8f32b1258daaa5e2ca24d17e2393\n"
                + "size 12345\n";
        world.write("datapacks/pack/pack.png", pointer.getBytes(StandardCharsets.UTF_8));
        world.write("datapacks/pack/README.md",
                pointer.replace("oid", "ext-0-foo sha256:ffff\noid").getBytes(StandardCharsets.UTF_8));
        world.write("data/pointer-like.dat", pointer.getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> files = world.files();

        BackupResult result = engine.backupNow(world, BackupTrigger.MANUAL);

        assertEquals(BackupStatus.SUCCESS, result.status(), result.destinations().toString());
        assertSameFiles(files, restore(result.backupId(), "Tricky restored"));
        assertSameFiles(files, world.path());
    }

    @Test
    void deletedBackupsLeaveTheRemoteAndThisComputerAndStayGoneAfterARestart() throws Exception {
        Path remote = bareRepository(root.resolve("remote.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Pruned");
        WorldArchiveConfig config = remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP);
        engine = start(root, config);
        List<BackupId> backups = backupOnThreeMinutes(world);
        assertTrue(await(engine.git.deleteLocalSnapshot(world.id(), backups.get(0))), "cleanup kept only the remote copy");

        List<BackupResult> deleted = await(engine.recovery.deleteBackups(
                List.of(request(backups.get(0)), request(backups.get(1))), ProgressListener.NO_OP));

        assertTrue(deleted.stream().allMatch(result -> result.status() == BackupStatus.SUCCESS), deleted.toString());
        assertEquals(Set.of(backups.get(2)), remoteBranches(remote).keySet());
        assertEquals(commit(backups.get(2), world), remoteMain(remote));
        assertEquals(4, fileCount(engine.git.repositoryFor(world.id()).resolve("lfs/objects")), "only the kept backup's LFS objects remain");
        engine.close();
        engine = start(root, config);
        await(engine.imports.rebuildLocal());
        assertEquals(List.of(backups.get(2)), engine.records(world.id()).stream()
                .map(record -> record.manifest().backupId())
                .toList());
    }

    /** Git exits 0 and answers "missing" for a blob whose header it cannot read. */
    @Test
    void aDeleteFreesNothingWhileGitCannotReadWhatAKeptBackupUses() throws Exception {
        engine = start(root, Engine.onlyDestination(DestinationType.GIT));
        TestWorld world = TestWorld.create(engine, "Unreadable");
        BackupId deleted = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        engine.clock.advance(Duration.ofMinutes(1));
        world.write("level.dat", bytes(4_096, 74));
        BackupId kept = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        Path repository = engine.git.repositoryFor(world.id());
        String pointer = git(repository, "rev-parse", commit(kept, world) + ":region/r.0.0.mca").strip();
        damageInKeptPack(repository, pointer);
        long before = fileCount(repository.resolve("lfs/objects"));

        BackupResult result = delete(deleted);

        assertEquals(BackupStatus.SUCCESS, result.status(), result.destinations().toString());
        assertEquals(List.of(kept), await(engine.git.listSnapshots(Optional.of(world.id()))).stream()
                .map(GitSnapshot::backupId)
                .toList());
        assertTrue(Files.exists(lfsObject(repository, world.files().get("region/r.0.0.mca"))), "the kept backup uses it");
        assertEquals(before, fileCount(repository.resolve("lfs/objects")), "nothing was swept");
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> await(engine.git.compactCurrentStorage(world.id())));
        assertTrue(failure.getCause().getMessage().contains("none of its large files were removed"), failure.toString());
    }

    @Test
    void aFinishedDeleteIsNotReportedAsFailedWhenItsSpaceCannotBeFreed() throws Exception {
        Assumptions.assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        engine = start(root, Engine.onlyDestination(DestinationType.GIT));
        TestWorld world = TestWorld.create(engine, "Locked objects");
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        Path locked = Files.createDirectories(engine.git.repositoryFor(world.id()).resolve("lfs/objects/locked"));
        Files.setPosixFilePermissions(locked, Set.of());
        try {
            BackupResult result = delete(backupId);

            assertEquals(BackupStatus.SUCCESS, result.status(), result.destinations().toString());
            assertTrue(engine.records(world.id()).isEmpty());
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
        await(engine.git.compactCurrentStorage(world.id()));
        assertEquals(0, fileCount(engine.git.repositoryFor(world.id()).resolve("lfs/objects")), "the next try frees it");
    }

    @Test
    void locksLeftByAStoppedGitDoNotBlockTheNextBackupOrDelete() throws Exception {
        Path remote = bareRepository(root.resolve("locked.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Locked");
        WorldArchiveConfig config = remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP);
        engine = start(root, config);
        BackupId first = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        engine.close();
        Path repository = engine.git.repositoryFor(world.id());
        List<Path> locks = List.of(
                repository.resolve("config.lock"),
                repository.resolve("packed-refs.lock"),
                repository.resolve(GitSnapshot.refName(world.id(), first) + ".lock"));
        for (Path lock : locks) {
            Files.write(lock, new byte[0]);
            Files.setLastModifiedTime(lock, FileTime.from(Instant.now().minus(Duration.ofMinutes(10))));
        }
        engine = start(root, config);
        engine.clock.advance(Duration.ofMinutes(1));
        world.write("level.dat", bytes(4_096, 71));

        BackupResult next = engine.backupNow(world, BackupTrigger.MANUAL);
        BackupResult deleted = delete(first);

        assertEquals(SyncStatus.SYNCED, gitCopy(next).syncStatus(), next.destinations().toString());
        assertEquals(BackupStatus.SUCCESS, deleted.status(), deleted.destinations().toString());
        assertTrue(locks.stream().noneMatch(Files::exists));
    }

    @Test
    void anOldPackFileThatStaysStopsNothingAndAnOldLockThatStaysStopsADeleteBeforeTheRemote() throws Exception {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path remote = bareRepository(root.resolve("leftovers.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Leftovers");
        engine = start(root, remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        Map<String, byte[]> files = world.files();
        BackupId first = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        Path repository = engine.git.repositoryFor(world.id());
        git(repository, "repack", "-adq");
        Path packs = repository.resolve("objects/pack");
        List<Path> realPacks;
        try (Stream<Path> packed = Files.list(packs)) {
            realPacks = packed.toList();
        }
        assertFalse(realPacks.isEmpty());
        Path oldPack = Files.write(packs.resolve("tmp_pack_old"), bytes(64, 1));
        Path newPack = Files.write(packs.resolve("tmp_pack_new"), bytes(64, 2));
        Files.setPosixFilePermissions(oldPack, PosixFilePermissions.fromString("r--r--r--"));
        Path lockFolder = Files.createDirectories(repository.resolve("refs/stuck"));
        for (Path old : Stream.concat(realPacks.stream(), Stream.of(oldPack)).toList()) {
            makeOld(old);
        }

        BackupResult synced = whileNothingCanBeDeletedIn(packs,
                () -> await(engine.recovery.syncBackup(first, ProgressListener.NO_OP)));
        assertEquals(BackupStatus.SUCCESS, synced.status(), synced.destinations().toString());
        assertTrue(Files.exists(oldPack), "the test needs a pack file that could not be removed");

        Path oldLock = Files.write(lockFolder.resolve("old.lock"), new byte[0]);
        makeOld(oldLock);
        BackupResult deleted = whileNothingCanBeDeletedIn(lockFolder, () -> delete(first));
        assertEquals(BackupStatus.FAILED, deleted.status(), deleted.destinations().toString());
        assertEquals(Set.of(first), remoteBranches(remote).keySet());

        engine.clock.advance(Duration.ofMinutes(1));
        world.write("level.dat", bytes(4_096, 72));
        BackupResult next = engine.backupNow(world, BackupTrigger.MANUAL);
        assertEquals(BackupStatus.SUCCESS, next.status(), next.destinations().toString());
        assertFalse(Files.exists(oldPack));
        assertFalse(Files.exists(oldLock));
        assertTrue(Files.exists(newPack), "a new pack file may belong to a Git command that is still running");
        assertTrue(realPacks.stream().allMatch(Files::exists));
        assertSameFiles(files, restore(first, "Leftovers restored"));
    }

    @Test
    void anEmptyRepositoryFolderMadeBeforeTheFirstBackupIsSetUpByIt() throws Exception {
        engine = start(root, Engine.onlyDestination(DestinationType.GIT));
        TestWorld world = TestWorld.create(engine, "Opened");
        Map<String, byte[]> files = world.files();
        // WorldArchive 0.3.9 made this folder when the player opened the backup folder first.
        Files.createDirectories(engine.git.repositoryFor(world.id()));

        BackupResult result = engine.backupNow(world, BackupTrigger.MANUAL);

        assertEquals(BackupStatus.SUCCESS, result.status(), result.destinations().toString());
        assertSameFiles(files, restore(result.backupId(), "Opened restored"));
    }

    /** A sync tool removed the empty refs folder after Git packed the refs: the next backup keeps every snapshot. */
    @Test
    void aRepositoryWhoseRefsFolderWasRemovedKeepsItsSnapshots() throws Exception {
        TestWorld world = TestWorld.create(root.resolve("saves"), "Packed");
        engine = start(root, remoteConfig(world, bareRepository(root.resolve("packed.git")), RemoteUpload.EVERY_BACKUP));
        Map<String, byte[]> files = world.files();
        BackupId first = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        Path repository = engine.git.repositoryFor(world.id());
        git(repository, "pack-refs", "--all");
        deleteTree(repository.resolve("refs"));
        engine.clock.advance(Duration.ofMinutes(1));
        world.write("level.dat", bytes(4_096, 9));

        BackupResult second = engine.backupNow(world, BackupTrigger.MANUAL);

        assertEquals(BackupStatus.SUCCESS, second.status(), second.destinations().toString());
        assertEquals(2, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
        assertSameFiles(files, restore(first, "Packed first"));
    }

    @Test
    void aProtectedMainNeverFailsAnUploadAndOnlyBlocksDeletingTheBackupItShows() throws Exception {
        Path remote = bareRepository(root.resolve("protected.git"));
        Path hook = remote.resolve("hooks").resolve("pre-receive");
        Files.writeString(hook, """
                #!/bin/sh
                while read old new ref; do
                  if [ "$ref" = "refs/heads/main" ] && [ "$old" != "%s" ]; then
                    echo "main is protected" >&2
                    exit 1
                  fi
                done
                """.formatted(NO_COMMIT));
        assertTrue(hook.toFile().setExecutable(true));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Protected");
        engine = start(root, remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        BackupId shown = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        engine.clock.advance(Duration.ofMinutes(1));
        world.write("level.dat", bytes(4_096, 72));

        BackupResult newer = engine.backupNow(world, BackupTrigger.MANUAL);
        String before = git(remote, "for-each-ref", "--format=%(refname) %(objectname)");
        BackupResult refused = delete(shown);
        String afterRefusal = git(remote, "for-each-ref", "--format=%(refname) %(objectname)");
        BackupResult allowed = delete(newer.backupId());

        assertEquals(SyncStatus.SYNCED, gitCopy(newer).syncStatus(), newer.destinations().toString());
        assertEquals(commit(shown, world), remoteMain(remote));
        assertEquals(DestinationStatus.FAILED, gitCopy(refused).status());
        assertEquals(before, afterRefusal);
        assertEquals(BackupStatus.SUCCESS, allowed.status(), allowed.destinations().toString());
        assertEquals(Set.of(shown), remoteBranches(remote).keySet());
    }

    @Test
    void deletingWhileTheRemoteIsUnreachableRemovesNothingAndWorksLater() throws Exception {
        Path remote = bareRepository(root.resolve("travelling.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Offline");
        engine = start(root, remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        Path away = Files.move(remote, root.resolve("unplugged.git"));

        BackupResult refused = delete(backupId);

        assertEquals(DestinationStatus.FAILED, gitCopy(refused).status());
        assertTrue(gitCopy(refused).message().orElseThrow().contains("could not be reached"),
                gitCopy(refused).message().orElseThrow());
        assertEquals(1, engine.records(world.id()).size());
        assertEquals(1, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
        Files.move(away, remote);
        assertEquals(BackupStatus.SUCCESS, delete(backupId).status());
        assertTrue(remoteBranches(remote).isEmpty());
    }

    @Test
    void aLostOrRottedObjectOrRepositoryIsRestoredFromTheRemoteAndRepairedHere() throws Exception {
        Path remote = bareRepository(root.resolve("rescue.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Rescued");
        engine = start(root, remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        Map<String, byte[]> files = world.files();
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        Path repository = engine.git.repositoryFor(world.id());
        Path region = lfsObject(repository, files.get("region/r.0.0.mca"));
        Files.delete(region);

        assertSameFiles(files, restore(backupId, "Rescued once"));
        BackupResult verified = await(engine.recovery.verifyBackup(backupId, ProgressListener.NO_OP));
        assertEquals(VerificationStatus.VERIFIED, gitCopy(verified).verificationStatus());
        assertTrue(Files.isRegularFile(region), "the object is back on this computer");

        rot(region);
        assertSameFiles(files, restore(backupId, "Rescued from rot"));
        assertArrayEquals(files.get("region/r.0.0.mca"), Files.readAllBytes(region), "the object is repaired here");

        deleteTree(repository);
        assertSameFiles(files, restore(backupId, "Rescued twice"));
        assertEquals(1, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
    }

    /**
     * An LFS object rotted in place: same size, other bytes. Verify finds it and sets it aside, so
     * the next backup of the unchanged file writes the object again from the capture.
     */
    @Test
    void aBackupAfterVerifyFoundADamagedLfsObjectStoresTheFileIntactAgain() throws Exception {
        engine = start(root, Engine.onlyDestination(DestinationType.GIT));
        TestWorld world = TestWorld.create(engine, "Rot");
        BackupId first = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        rot(lfsObject(engine.git.repositoryFor(world.id()), world.files().get("region/r.0.0.mca")));
        assertEquals(VerificationStatus.FAILED, gitCopy(await(engine.recovery.verifyBackup(
                first, ProgressListener.NO_OP))).verificationStatus());
        engine.clock.advance(Duration.ofMinutes(5));
        world.write("level.dat", bytes(4_096, 77));

        BackupResult second = engine.backupNow(world, BackupTrigger.MANUAL);

        assertEquals(BackupStatus.SUCCESS, second.status(), second.destinations().toString());
        BackupResult verified = await(engine.recovery.verifyBackup(second.backupId(), ProgressListener.NO_OP));
        assertEquals(VerificationStatus.VERIFIED, gitCopy(verified).verificationStatus(), verified.toString());
    }

    @Test
    void aDamagedGitCopyWithoutARemoteIsNeverRestored() throws Exception {
        engine = start(root, Engine.onlyDestination(DestinationType.GIT));
        TestWorld world = TestWorld.create(engine, "Damaged");
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        Files.delete(lfsObject(engine.git.repositoryFor(world.id()), world.files().get("region/r.0.0.mca")));

        assertThrows(ExecutionException.class, () -> restore(backupId, "Damaged restored"));

        try (Stream<Path> saves = Files.list(engine.saves)) {
            assertEquals(List.of(world.path()), saves.toList());
        }
    }

    @Test
    void hooksInsideTheRepositoryNeverRun() throws Exception {
        Path remote = bareRepository(root.resolve("hooked.git"));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Hooked");
        engine = start(root, remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        BackupId first = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        Path marker = root.resolve("a hook ran");
        for (String name : List.of("pre-push", "reference-transaction", "post-checkout", "pre-auto-gc")) {
            Path hook = engine.git.repositoryFor(world.id()).resolve("hooks").resolve(name);
            Files.createDirectories(hook.getParent());
            Files.writeString(hook, "#!/bin/sh\ntouch '" + marker + "'\nexit 1\n");
            assertTrue(hook.toFile().setExecutable(true));
        }
        engine.clock.advance(Duration.ofMinutes(1));
        world.write("level.dat", bytes(4_096, 73));

        BackupResult second = engine.backupNow(world, BackupTrigger.MANUAL);
        BackupResult deleted = delete(first);

        assertEquals(SyncStatus.SYNCED, gitCopy(second).syncStatus(), second.destinations().toString());
        assertEquals(BackupStatus.SUCCESS, deleted.status(), deleted.destinations().toString());
        assertFalse(Files.exists(marker));
    }

    @Test
    void aGameFolderReachedThroughALinkBacksUpAndRestores() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Windows"), "links need extra rights on Windows");
        Path linked = Files.createSymbolicLink(root.resolve("linked-game"), Files.createDirectories(root.resolve("real-game")));
        engine = start(linked, Engine.onlyDestination(DestinationType.GIT));
        TestWorld world = TestWorld.create(engine, "Linked");
        Map<String, byte[]> files = world.files();

        BackupResult result = engine.backupNow(world, BackupTrigger.MANUAL);

        assertEquals(BackupStatus.SUCCESS, result.status(), result.destinations().toString());
        assertSameFiles(files, restore(result.backupId(), "Linked restored"));
    }

    @Test
    void anImportSkipsBackupsWhoseIdentityTwoCommitsClaimAndKeepsTheRest() throws Exception {
        Path remote = bareRepository(root.resolve("shared.git"));
        Path laptop = root.resolve("laptop");
        TestWorld world = TestWorld.create(laptop.resolve("saves"), "Shared");
        engine = start(laptop, remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        List<BackupId> backups = backupOnThreeMinutes(world);
        engine.close();
        String claimed = git(remote, "rev-parse", remoteBranch(remote, backups.get(0))).strip();
        // The same tree, message and time committed by someone else gives another commit.
        String time = "@" + git(remote, "log", "-1", "--format=%ct", claimed).strip() + " +0000";
        String rival = git(remote, git(remote, "log", "-1", "--format=%B", claimed).getBytes(StandardCharsets.UTF_8),
                Map.of("GIT_AUTHOR_NAME", "Someone Else", "GIT_AUTHOR_EMAIL", "someone@example.invalid",
                        "GIT_COMMITTER_NAME", "Someone Else", "GIT_COMMITTER_EMAIL", "someone@example.invalid",
                        "GIT_AUTHOR_DATE", time, "GIT_COMMITTER_DATE", time),
                "commit-tree", git(remote, "rev-parse", claimed + "^{tree}").strip()).strip();
        git(remote, "update-ref", "refs/heads/backups/rival/" + backups.get(0), rival);

        engine = start(root.resolve("desktop"), Engine.onlyDestination(DestinationType.GIT));
        ImportPreview preview = await(engine.imports.previewGit(remote.toString()));
        engine.importAll(preview);

        assertNotEquals(claimed, rival);
        assertEquals(List.of(ImportDisposition.ADD, ImportDisposition.ADD), preview.items().stream()
                .map(item -> item.disposition()).toList());
        assertTrue(preview.issues().stream().anyMatch(issue -> issue.contains(backups.get(0).toString())), preview.issues().toString());
        assertTrue(engine.catalog.find(backups.get(0)).isEmpty());
        assertTrue(engine.catalog.find(backups.get(1)).isPresent());
        assertTrue(engine.catalog.find(backups.get(2)).isPresent());
    }

    private static void makeOld(Path file) throws IOException {
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(Duration.ofMinutes(10))));
    }

    private static <T> T whileNothingCanBeDeletedIn(Path folder, Callable<T> work) throws Exception {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            Assumptions.assumeFalse(Files.isWritable(folder), "permissions do not apply to this user");
            return work.call();
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    private List<BackupId> backupOnThreeMinutes(TestWorld world) throws Exception {
        List<BackupId> backups = new ArrayList<>();
        for (int minute = 0; minute < 3; minute++) {
            if (minute > 0) {
                engine.clock.advance(Duration.ofMinutes(1));
                world.write("level.dat", bytes(4_096, 60 + minute));
            }
            BackupResult result = engine.backupNow(world, BackupTrigger.MANUAL);
            assertEquals(SyncStatus.SYNCED, gitCopy(result).syncStatus(), result.destinations().toString());
            backups.add(result.backupId());
        }
        return backups;
    }

    private static WorldArchiveConfig gitOnly(TestWorld world, Path remote) {
        return Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults()));
    }

    private static Engine start(Path home, WorldArchiveConfig config) {
        return new Engine(home, new Engine.TestClock(Instant.parse("2026-09-01T12:00:00Z")), config, SourceCaptureObserver.NONE);
    }

    private Path restore(BackupId backupId, String name) throws Exception {
        return await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(backupId, engine.saves, name), ProgressListener.NO_OP)).restoredWorldDirectory();
    }

    private BackupResult delete(BackupId backupId) throws Exception {
        return engine.delete(backupId, ProgressListener.NO_OP);
    }

    private DeleteBackupRequest request(BackupId backupId) throws Exception {
        return engine.confirmedDelete(backupId);
    }

    private String commit(BackupId backupId, TestWorld world) throws Exception {
        return git(engine.git.repositoryFor(world.id()), "rev-parse", GitSnapshot.refName(world.id(), backupId)).strip();
    }

    /**
     * Flips one byte in the middle of the object, which keeps its size, as when a disk sector goes
     * bad. The bytes go to a new file that replaces the object: Git LFS hard-links objects into a
     * remote on the same drive, and a remote elsewhere keeps its own intact copy.
     */
    private static void rot(Path object) throws IOException {
        byte[] rotten = Files.readAllBytes(object);
        rotten[rotten.length / 2] ^= 0x40;
        Path replacement = Files.write(object.resolveSibling("rotten"), rotten);
        Files.move(replacement, object, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Git's gc does not read the blobs of a pack with a .keep file, so it succeeds despite the damage. */
    private static void damageInKeptPack(Path repository, String blob) throws Exception {
        git(repository, "repack", "-a", "-d", "-q", "--window=0");
        Path index;
        try (Stream<Path> packs = Files.list(repository.resolve("objects/pack"))) {
            index = packs.filter(file -> file.toString().endsWith(".idx")).findFirst().orElseThrow();
        }
        String name = index.getFileName().toString().replace(".idx", "");
        String[] entry = git(repository, "verify-pack", "-v", index.toString()).lines()
                .filter(line -> line.startsWith(blob))
                .findFirst()
                .orElseThrow()
                .split(" +");
        int length = Integer.parseInt(entry[3]);
        int offset = Integer.parseInt(entry[4]);
        Files.createFile(index.resolveSibling(name + ".keep"));
        Path pack = index.resolveSibling(name + ".pack");
        byte[] bytes = Files.readAllBytes(pack);
        Arrays.fill(bytes, offset, offset + length, (byte) 0xff);
        Files.move(Files.write(index.resolveSibling("damaged"), bytes), pack, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void deleteTree(Path folder) throws IOException {
        try (Stream<Path> paths = Files.walk(folder)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
