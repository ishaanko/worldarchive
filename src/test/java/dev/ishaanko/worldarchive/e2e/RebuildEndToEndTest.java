package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.TestWorld.bytes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.importing.ImportSummary;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.support.LockedFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RebuildEndToEndTest {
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
    void aDamagedBackupListIsSetAsideAndTheBackupsAreListedAgain() throws Exception {
        engine = start(Engine.defaultConfig());
        TestWorld world = TestWorld.create(engine, "Damaged List");
        BackupId labeled = await(engine.backup(world, BackupTrigger.MANUAL, Optional.of("Castle"))).backupId();
        engine.clock.advance(Duration.ofMinutes(1));
        world.write("level.dat", bytes(4_096, 81));
        BackupId plain = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        engine.close();
        Files.writeString(engine.catalogFile(), "not-json");

        engine = start(Engine.defaultConfig());
        ImportSummary summary = await(engine.imports.rebuildLocal());

        assertEquals(2, summary.added(), summary.message());
        assertEquals(Optional.of("Castle"), engine.catalog.find(labeled).orElseThrow().manifest().label());
        assertEquals(Set.of(DestinationType.GIT, DestinationType.ZIP), copies(plain));
        try (Stream<Path> files = Files.list(engine.storage)) {
            Path aside = files.filter(file -> file.getFileName().toString().startsWith("catalog.json.corrupt-"))
                    .findFirst()
                    .orElseThrow();
            assertEquals("not-json", Files.readString(aside));
        }
    }

    @Test
    void aBackupListDamagedInOneRecordKeepsTheOthersAsTheyWere() throws Exception {
        Path remote = Files.createDirectories(root.resolve("remote.git"));
        new ProcessBuilder("git", "init", "--bare", "--quiet", remote.toString()).start().waitFor();
        TestWorld world = TestWorld.create(root.resolve("saves"), "Mirrored");
        WorldArchiveConfig config = Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults()));
        engine = start(config);
        BackupId remoteOnly = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        engine.clock.advance(Duration.ofMinutes(1));
        world.write("level.dat", bytes(4_096, 82));
        BackupId synced = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        assertTrue(await(engine.git.deleteLocalSnapshot(world.id(), remoteOnly)), "cleanup kept only the remote copy");
        engine.close();
        damage(engine.catalogFile(), synced);

        engine = start(config);
        await(engine.imports.rebuildLocal());

        assertEquals(SyncStatus.PENDING, gitCopy(synced).syncStatus(), "the next Sync proves it");
        assertEquals(SyncStatus.SYNCED, gitCopy(remoteOnly).syncStatus());
        await(engine.recovery.verifyBackup(remoteOnly, ProgressListener.NO_OP));
        assertEquals(VerificationStatus.VERIFIED, gitCopy(remoteOnly).verificationStatus());
    }

    // exFAT, FAT and HFS+ drives do this on macOS, and open a file by either form. Where the forms are two names, a
    // second link to the archive takes the place of the other one.
    @Test
    void anArchiveThatTheDriveListsInAnotherUnicodeFormIsTheListedBackup() throws Exception {
        engine = start(Engine.onlyDestination(DestinationType.ZIP));
        TestWorld world = TestWorld.create(engine, "Caf\u00e9");
        BackupResult backup = engine.backupNow(world, BackupTrigger.MANUAL);
        Path archive = engine.zipFolder(world.id()).resolve(
                backup.destination(DestinationType.ZIP).orElseThrow().artifactId().orElseThrow());
        Path listedByTheDrive = archive.resolveSibling(
                Normalizer.normalize(archive.getFileName().toString(), Normalizer.Form.NFD));
        Files.move(Files.move(archive, archive.resolveSibling("moved")), listedByTheDrive);
        if (Files.notExists(archive)) {
            Files.createLink(archive, listedByTheDrive);
        }

        ImportSummary summary = await(engine.imports.rebuildLocal());

        assertEquals(1, summary.unchanged(), summary.message());
        assertEquals(0, summary.conflicts(), summary.message());
    }

    @Test
    void aBrokenRepositoryHidesNoOtherBackupAndForgetsNoDeletion() throws Exception {
        engine = start(Engine.defaultConfig());
        TestWorld broken = TestWorld.create(engine, "Broken");
        BackupId deleted = engine.backupNow(broken, BackupTrigger.MANUAL).backupId();
        assertEquals(BackupStatus.SUCCESS, engine.delete(deleted, ProgressListener.NO_OP).status());
        engine.clock.advance(Duration.ofMinutes(1));
        BackupId brokenBackup = engine.backupNow(broken, BackupTrigger.MANUAL).backupId();
        List<BackupId> healthyBackups = new ArrayList<>();
        for (int world = 0; world < 5; world++) {
            TestWorld healthy = TestWorld.create(engine, "Healthy " + world);
            healthyBackups.add(engine.backupNow(healthy, BackupTrigger.MANUAL).backupId());
        }
        engine.close();
        Files.delete(engine.catalogFile());
        Files.writeString(engine.git.repositoryFor(broken.id()).resolve("HEAD"), "not a ref\n");

        engine = start(Engine.defaultConfig());
        ImportSummary summary = await(engine.imports.rebuildLocal());

        assertEquals(6, summary.added(), summary.message());
        assertEquals(1, summary.issues(), summary.message());
        assertEquals(Set.of(DestinationType.ZIP), copies(brokenBackup));
        for (BackupId healthyBackup : healthyBackups) {
            assertEquals(Set.of(DestinationType.GIT, DestinationType.ZIP), copies(healthyBackup));
        }
        assertTrue(Files.readString(engine.storage.resolve("deleted-backups.txt")).contains(deleted.toString()),
                "the unreadable repository may still hold the deleted backup");
    }

    // The scan makes the lock file of the first world it reads, and then waits for the list of import sources.
    @Test
    void aWorldThatChangesWhileTheScanIsAtAnotherIsReadAgain() throws Exception {
        WorldArchiveConfig config = Engine.onlyDestination(DestinationType.GIT);
        engine = start(config);
        Map<Path, TestWorld> worlds = new LinkedHashMap<>();
        Map<Path, BackupId> removed = new LinkedHashMap<>();
        for (String name : List.of("One", "Two")) {
            TestWorld world = TestWorld.create(engine, name);
            Path repository = engine.git.repositoryFor(world.id());
            Path lockFile = repository.resolveSibling(repository.getFileName() + ".worldarchive.lock");
            worlds.put(lockFile, world);
            removed.put(lockFile, engine.backupNow(world, BackupTrigger.MANUAL).backupId());
            engine.clock.advance(Duration.ofMinutes(1));
            engine.backupNow(world, BackupTrigger.MANUAL);
        }
        engine.close();
        Files.delete(engine.catalogFile());
        for (Path lockFile : worlds.keySet()) {
            Files.delete(lockFile);
        }

        engine = start(config);
        CompletionStage<ImportSummary> rebuild =
                new LockedFile(engine.storage.resolve("import-sources.json")).withLock(() -> {
                    CompletionStage<ImportSummary> started = engine.imports.rebuildLocal();
                    try {
                        Path other = untouched(worlds.keySet());
                        WorldId changed = worlds.get(other).id();
                        assertTrue(await(engine.git.deleteLocalSnapshot(changed, removed.get(other))));
                        engine.git.compactNow(changed);
                    } catch (Exception failure) {
                        throw new IOException(failure);
                    }
                    return started;
                });
        ImportSummary summary = await(rebuild);

        assertEquals(0, summary.issues(), summary.message());
        assertEquals(3, summary.added(), summary.message());
    }

    // Reads show in access times, so the test is skipped on a drive that does not record them.
    @Test
    void aStrayArchiveOpensNoListedArchive() throws Exception {
        WorldArchiveConfig config = Engine.onlyDestination(DestinationType.ZIP);
        engine = start(config);
        TestWorld world = TestWorld.create(engine, "Stray");
        for (int backup = 0; backup < 3; backup++) {
            world.write("level.dat", bytes(4_096, 90 + backup));
            engine.backupNow(world, BackupTrigger.MANUAL);
            engine.clock.advance(Duration.ofMinutes(1));
        }
        engine.close();
        Path folder = engine.zipFolder(world.id()).resolve(world.id().toString());
        List<Path> listed;
        try (Stream<Path> files = Files.list(folder)) {
            listed = files.filter(file -> file.getFileName().toString().endsWith(".zip")).toList();
        }
        assertEquals(3, listed.size());
        Files.writeString(folder.resolve("20260901T120000000Z_" + BackupId.create() + ".zip"), "not a zip");
        assumeTrue(readsAreRecorded(root.resolve("probe")), "this drive does not record when a file is read");
        for (Path archive : listed) {
            Files.setAttribute(archive, "lastAccessTime", FileTime.fromMillis(0));
        }

        engine = start(config);
        ImportSummary summary = await(engine.imports.rebuildLocal());

        assertEquals(1, summary.issues(), summary.message());
        assertEquals(0, summary.added(), summary.message());
        for (Path archive : listed) {
            assertEquals(FileTime.fromMillis(0), Files.getAttribute(archive, "lastAccessTime"), archive + " was opened");
        }
    }

    private static boolean readsAreRecorded(Path probe) throws Exception {
        Files.writeString(probe, "probe");
        Files.setAttribute(probe, "lastAccessTime", FileTime.fromMillis(0));
        Files.readAllBytes(probe);
        return !Files.getAttribute(probe, "lastAccessTime").equals(FileTime.fromMillis(0));
    }

    @Test
    void aBackupThatFinishesDuringTheRebuildKeepsItsOwnRecord() throws Exception {
        Path remote = Files.createDirectories(root.resolve("slow.git"));
        new ProcessBuilder("git", "init", "--bare", "--quiet", remote.toString()).start().waitFor();
        Path pushing = root.resolve("push-started");
        Path release = root.resolve("push-released");
        Path hook = remote.resolve("hooks").resolve("pre-receive");
        Files.writeString(hook, "#!/bin/sh\ntouch '" + pushing + "'\nwhile [ ! -e '" + release + "' ]; do sleep 0.05; done\n");
        assertTrue(hook.toFile().setExecutable(true));
        TestWorld world = TestWorld.create(root.resolve("saves"), "Busy");
        engine = start(Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults())));

        CompletableFuture<BackupResult> backup = engine.backup(world, BackupTrigger.MANUAL, Optional.empty())
                .toCompletableFuture();
        awaitFile(pushing);
        awaitArchive(world);
        CompletableFuture<ImportSummary> rebuild = engine.imports.rebuildLocal().toCompletableFuture();
        Thread.sleep(300);
        assertFalse(rebuild.isDone(), "the rebuild waits while the world's backup is still being written");
        Files.createFile(release);

        BackupResult created = await(backup);
        ImportSummary summary = await(rebuild);
        assertEquals(BackupStatus.SUCCESS, created.status(), created.destinations().toString());
        assertEquals(0, summary.added(), summary.message());
        DestinationResult git = engine.catalog.find(created.backupId()).orElseThrow().result().destinations().stream()
                .filter(destination -> destination.destination() == DestinationType.GIT)
                .findFirst()
                .orElseThrow();
        assertEquals(SyncStatus.SYNCED, git.syncStatus());
    }

    private static void damage(Path catalog, BackupId backupId) throws Exception {
        JsonObject list = JsonParser.parseString(Files.readString(catalog)).getAsJsonObject();
        for (JsonElement record : list.getAsJsonArray("records")) {
            JsonObject result = record.getAsJsonObject().getAsJsonObject("result");
            if (result.get("backupId").getAsString().equals(backupId.toString())) {
                result.getAsJsonArray("destinations").get(0).getAsJsonObject().addProperty("syncStatus", "HALF");
            }
        }
        Files.writeString(catalog, list.toString());
    }

    private DestinationResult gitCopy(BackupId backupId) throws Exception {
        return engine.catalog.find(backupId).orElseThrow().result().destinations().stream()
                .filter(destination -> destination.destination() == DestinationType.GIT)
                .findFirst()
                .orElseThrow();
    }

    private Set<DestinationType> copies(BackupId backupId) throws Exception {
        return engine.catalog.find(backupId).orElseThrow().result().destinations().stream()
                .map(DestinationResult::destination)
                .collect(Collectors.toSet());
    }

    /** Waits for the first of the two files and returns the other one. */
    private static Path untouched(Collection<Path> files) throws InterruptedException {
        long deadline = System.nanoTime() + Engine.TIMEOUT.toNanos();
        while (files.stream().noneMatch(Files::exists)) {
            assertTrue(System.nanoTime() < deadline, "the scan read no world");
            Thread.sleep(20);
        }
        return files.stream().filter(file -> !Files.exists(file)).findFirst().orElseThrow();
    }

    private static void awaitFile(Path file) throws InterruptedException {
        long deadline = System.nanoTime() + Engine.TIMEOUT.toNanos();
        while (!Files.exists(file)) {
            assertTrue(System.nanoTime() < deadline, file + " never appeared");
            Thread.sleep(20);
        }
    }

    private void awaitArchive(TestWorld world) throws Exception {
        long deadline = System.nanoTime() + Engine.TIMEOUT.toNanos();
        Path folder = engine.zipFolder(world.id()).resolve(world.id().toString());
        while (!Files.isDirectory(folder) || !hasArchive(folder)) {
            assertTrue(System.nanoTime() < deadline, "the ZIP backup never appeared");
            Thread.sleep(20);
        }
    }

    private static boolean hasArchive(Path folder) throws Exception {
        try (Stream<Path> files = Files.list(folder)) {
            return files.anyMatch(file -> file.getFileName().toString().endsWith(".zip"));
        }
    }

    private Engine start(WorldArchiveConfig config) {
        return new Engine(root, new Engine.TestClock(Instant.parse("2026-09-01T12:00:00Z")), config,
                SourceCaptureObserver.NONE);
    }
}
