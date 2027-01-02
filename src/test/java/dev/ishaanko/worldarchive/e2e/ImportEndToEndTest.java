package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.GitCli.lfsObject;
import static dev.ishaanko.worldarchive.e2e.TestWorld.assertSameFiles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.importing.ImportDisposition;
import dev.ishaanko.worldarchive.importing.ImportPreview;
import dev.ishaanko.worldarchive.importing.ImportSummary;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.storage.git.RegionFileBuilder;
import dev.ishaanko.worldarchive.support.FileSystemSafety;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImportEndToEndTest {
    private static final String SHARED = "data/shared.dat";
    /** The start of an AppleDouble file. */
    private static final byte[] APPLE_DOUBLE = {0, 5, 0x16, 7, 0, 2, 0, 0};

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
    void backupsPushedFromAnotherComputerCanBeImportedAndRestored() throws Exception {
        Path remote = root.resolve("shared.git");
        Files.createDirectories(remote);
        new ProcessBuilder("git", "init", "--bare", "--quiet", remote.toString()).start().waitFor();
        Path laptop = root.resolve("laptop");
        TestWorld world = TestWorld.create(laptop.resolve("saves"), "Travelling");
        engine = start(laptop, Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        Map<String, byte[]> backedUp = world.files();
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        engine.close();

        engine = start(root.resolve("desktop"), Engine.defaultConfig());
        ImportPreview preview = await(engine.imports.previewGit(remote.toString()));
        assertEquals(
                List.of(ImportDisposition.ADD),
                preview.items().stream().map(item -> item.disposition()).toList(),
                preview.issues().toString());
        ImportSummary summary = engine.importAll(preview);

        assertEquals(1, summary.added(), summary.message());
        assertTrue(engine.catalog.find(backupId).isPresent());
        assertSameFiles(backedUp, await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(backupId, engine.saves, "Travelling restored"),
                ProgressListener.NO_OP)).restoredWorldDirectory());
    }

    @Test
    void theFilesThatMacOsKeepsBesideArchivesAreNotReportedAsBrokenBackups() throws Exception {
        engine = start(root.resolve("mac"), Engine.onlyDestination(DestinationType.ZIP));
        TestWorld world = TestWorld.create(engine, "Travelling");
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        Path drive = Files.createDirectories(root.resolve("drive"));
        try (Stream<Path> stored = Files.list(engine.zipFolder(world.id()).resolve(world.id().toString()))) {
            for (Path file : stored.toList()) {
                Files.copy(file, drive.resolve(file.getFileName()));
                Files.write(drive.resolve("._" + file.getFileName()), APPLE_DOUBLE);
            }
        }
        engine.close();

        engine = start(root.resolve("pc"), Engine.onlyDestination(DestinationType.ZIP));
        ImportPreview preview = await(engine.imports.previewZip(drive));

        assertEquals(List.of(), preview.issues());
        assertEquals(1, engine.importAll(preview).added());
        assertTrue(engine.catalog.find(backupId).isPresent());
    }

    @Test
    void deletingAnImportedBackupAlsoRemovesItFromTheConnectedRemote() throws Exception {
        Path remote = root.resolve("github.git");
        Files.createDirectories(remote);
        new ProcessBuilder("git", "init", "--bare", "--quiet", remote.toString()).start().waitFor();
        Path laptop = root.resolve("laptop");
        TestWorld world = TestWorld.create(laptop.resolve("saves"), "Kept");
        WorldArchiveConfig connected = Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults()));
        engine = start(laptop, connected);
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        engine.close();
        Files.walk(laptop.resolve("worldarchive"))
                .sorted(java.util.Comparator.reverseOrder())
                .forEach(path -> path.toFile().delete());

        engine = start(laptop, connected);
        ImportPreview preview = await(engine.imports.previewGit(remote.toString()));
        engine.importAll(preview);
        BackupResult deleted = engine.delete(backupId, ProgressListener.NO_OP);

        assertEquals(BackupStatus.SUCCESS, deleted.status());
        String remoteRefs = new String(new ProcessBuilder(
                "git", "--git-dir", remote.toString(), "for-each-ref", "--format=%(refname)")
                .start().getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(remoteRefs.lines().noneMatch(ref -> ref.contains(backupId.toString())), remoteRefs);
    }

    @Test
    void aRemoteWithManyBranchesStillImports() throws Exception {
        Path remote = root.resolve("busy.git");
        Files.createDirectories(remote);
        new ProcessBuilder("git", "init", "--bare", "--quiet", remote.toString()).start().waitFor();
        Path laptop = root.resolve("laptop");
        TestWorld world = TestWorld.create(laptop.resolve("saves"), "Long Lived");
        engine = start(laptop, Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        engine.close();
        String main = new String(new ProcessBuilder("git", "--git-dir", remote.toString(), "rev-parse", "main")
                .start().getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
        StringBuilder refs = new StringBuilder();
        for (int index = 0; index < 300; index++) {
            refs.append("create refs/heads/topic/").append(index).append(' ').append(main).append('\n');
        }
        Process updateRef = new ProcessBuilder("git", "--git-dir", remote.toString(), "update-ref", "--stdin").start();
        updateRef.getOutputStream().write(refs.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        updateRef.getOutputStream().close();
        assertEquals(0, updateRef.waitFor());

        engine = start(root.resolve("desktop"), Engine.defaultConfig());
        ImportPreview preview = await(engine.imports.previewGit(remote.toString()));
        ImportSummary summary = engine.importAll(preview);

        assertEquals(1, summary.added(), summary.message() + " " + preview.issues());
        assertTrue(engine.catalog.find(backupId).isPresent());
    }

    @Test
    void aBackupThatIsStillListedOnlyDiffersWhenItsSnapshotIsAnotherOne() throws Exception {
        Path remote = GitCli.bareRepository(root.resolve("own.git"));
        Path laptop = root.resolve("laptop");
        TestWorld world = TestWorld.create(laptop.resolve("saves"), "Own");
        engine = start(laptop, GitCli.remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        BackupId listed = uploadBackup(world, 300);
        BackupId rewritten = uploadBackup(world, 301);
        BackupId deleted = uploadBackup(world, 302);
        Path copy = root.resolve("copy.git");
        GitCli.git(remote, "clone", "--quiet", "--mirror", remote.toString(), copy.toString());
        FileSystemSafety.deleteTree(copy.resolve("lfs"));
        Files.move(remote.resolve("lfs"), copy.resolve("lfs"));
        String branch = GitCli.remoteBranch(copy, rewritten);
        String message = GitCli.git(copy, "show", "--no-patch", "--format=%B", branch);
        GitCli.git(copy, "update-ref", branch, GitCli.git(copy, message.getBytes(StandardCharsets.UTF_8),
                Map.of("GIT_AUTHOR_NAME", "Other", "GIT_AUTHOR_EMAIL", "other@example.invalid",
                        "GIT_COMMITTER_NAME", "Other", "GIT_COMMITTER_EMAIL", "other@example.invalid",
                        "GIT_COMMITTER_DATE", GitCli.git(copy, "show", "--no-patch", "--format=%cI", branch).strip()),
                "commit-tree", branch + "^{tree}").strip());
        GitCli.git(copy, "update-ref", "refs/heads/main", GitCli.remoteBranch(copy, deleted));
        engine.delete(deleted, ProgressListener.NO_OP);

        ImportPreview preview = await(engine.imports.previewGit(copy.toString()));
        ImportSummary summary = engine.importAll(preview);

        assertEquals(Map.of(listed, ImportDisposition.UNCHANGED, rewritten, ImportDisposition.CONFLICT,
                        deleted, ImportDisposition.ADD),
                preview.items().stream().collect(Collectors.toMap(
                        item -> item.manifest().backupId(), item -> item.disposition())), preview.issues().toString());
        assertEquals(List.of(1, 1, 1), List.of(summary.added(), summary.unchanged(), summary.conflicts()));
    }

    /** The backups that need a damaged or missing file sit between good ones, and two of them share the damaged file. */
    @Test
    void aDamagedOrMissingFileFailsEveryBackupThatNeedsItAndTheOthersAreAdded() throws Exception {
        Path remote = GitCli.bareRepository(root.resolve("history.git"));
        Path laptop = root.resolve("laptop");
        TestWorld world = TestWorld.create(laptop.resolve("saves"), "History");
        engine = start(laptop, GitCli.remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        BackupId first = uploadBackup(world, 100);
        byte[] shared = TestWorld.bytes(8_192, 50);
        world.write(SHARED, shared);
        BackupId sharesOne = uploadBackup(world, 101);
        BackupId sharesTwo = uploadBackup(world, 102);
        world.delete(SHARED);
        BackupId goodOne = uploadBackup(world, 103);
        BackupId damagedAlone = uploadBackup(world, 104);
        BackupId goodTwo = uploadBackup(world, 105);
        BackupId missing = uploadBackup(world, 106);
        BackupId goodThree = uploadBackup(world, 107);
        Map<String, byte[]> newest = world.files();
        engine.close();
        Files.delete(lfsObject(remote, levelDat(106)));

        engine = start(root.resolve("desktop"), Engine.defaultConfig());
        assertEquals(Set.of(first), importGit(remote, Set.of(first)));
        Path repository = engine.git.repositoryFor(world.id());
        // Git LFS does not download an object again when one of its size is there.
        placeDamaged(lfsObject(repository, shared), shared.length);
        placeDamaged(lfsObject(repository, levelDat(104)), levelDat(104).length);

        assertEquals(Set.of(goodOne, goodTwo, goodThree), importGit(remote,
                Set.of(sharesOne, sharesTwo, goodOne, damagedAlone, goodTwo, missing, goodThree)));
        assertSameFiles(newest, await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(goodThree, engine.saves, "History restored"),
                ProgressListener.NO_OP)).restoredWorldDirectory());
    }

    @Test
    void anImportReadsASharedFileOnceAndTheNextImportReadsItAgain() throws Exception {
        Path remote = GitCli.bareRepository(root.resolve("shared-files.git"));
        Path laptop = root.resolve("laptop");
        TestWorld world = TestWorld.create(laptop.resolve("saves"), "Shared Files");
        byte[] shared = RegionFileBuilder.scattered(60);
        world.write("region/r.1.0.mca", shared);
        engine = start(laptop, GitCli.remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP));
        BackupId oldest = uploadBackup(world, 200);
        Set<BackupId> later = Set.of(uploadBackup(world, 201), uploadBackup(world, 202), uploadBackup(world, 203));
        byte[] whole = Files.readAllBytes(world.path().resolve("region/r.0.0.mca"));
        engine.close();
        engine = start(root.resolve("desktop"), Engine.defaultConfig());

        Path events = root.resolve("import.jfr");
        try (Recording recording = new Recording()) {
            recording.enable("jdk.FileRead").withThreshold(Duration.ZERO);
            recording.start();
            assertEquals(later, importGit(remote, later));
            recording.stop();
            recording.dump(events);
        }
        Path objects = engine.git.repositoryFor(world.id()).resolve("lfs").resolve("objects");
        Map<String, Long> read = RecordingFile.readAllEvents(events).stream()
                .filter(event -> event.getEventType().getName().equals("jdk.FileRead"))
                .filter(event -> event.getString("path") != null && event.getString("path").startsWith(objects.toString()))
                .collect(Collectors.groupingBy(event -> event.getString("path"),
                        Collectors.summingLong(event -> Math.max(0, event.getLong("bytesRead")))));
        assertEquals(GitCli.fileCount(objects), read.size(), "every object was read");
        for (Map.Entry<String, Long> object : read.entrySet()) {
            assertEquals(Files.size(Path.of(object.getKey())), object.getValue(), object.getKey());
        }

        placeDamaged(lfsObject(engine.git.repositoryFor(world.id()), whole), whole.length);
        assertEquals(Set.of(), importGit(remote, Set.of(oldest)));
    }

    private BackupId uploadBackup(TestWorld world, int seed) throws Exception {
        engine.clock.advance(Duration.ofMinutes(1));
        world.write("level.dat", levelDat(seed));
        BackupResult result = engine.backupNow(world, BackupTrigger.MANUAL);
        assertEquals(SyncStatus.SYNCED, GitCli.gitCopy(result).syncStatus(), result.toString());
        return result.backupId();
    }

    private static byte[] levelDat(int seed) {
        return TestWorld.bytes(4_096, seed);
    }

    private static void placeDamaged(Path object, int length) throws Exception {
        Files.createDirectories(object.getParent());
        Files.deleteIfExists(object);
        Files.write(object, TestWorld.bytes(length, 9_999));
    }

    /** @return which of the chosen backups the import added */
    private Set<BackupId> importGit(Path remote, Set<BackupId> chosen) throws Exception {
        ImportPreview preview = await(engine.imports.previewGit(remote.toString()));
        ImportSummary summary = await(engine.imports.execute(preview.token(), chosen));
        Set<BackupId> added = new HashSet<>();
        for (BackupId backupId : chosen) {
            if (engine.catalog.find(backupId).isPresent()) {
                added.add(backupId);
            }
        }
        assertEquals(added.size(), summary.added(), summary.message());
        return added;
    }

    private static Engine start(Path home, WorldArchiveConfig config) {
        return new Engine(
                home,
                new Engine.TestClock(Instant.parse("2026-09-01T12:00:00Z")),
                config,
                SourceCaptureObserver.NONE);
    }
}
