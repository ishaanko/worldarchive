package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.TestWorld.assertSameFiles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.config.DefaultDestinations;
import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldArchiveConfigStore;
import dev.ishaanko.worldarchive.config.WorldIdentityStore;
import dev.ishaanko.worldarchive.core.CreateBackupRequest;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.runtime.RuntimeState;
import dev.ishaanko.worldarchive.settings.SettingsService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The folder with the backups has another path now, and the player saves that path in the settings of the same game. */
class MovedFolderEndToEndTest {
    private final Engine.TestClock clock = new Engine.TestClock(Instant.parse("2026-09-01T12:00:00Z"));

    @TempDir
    Path temporary;

    private Path root;
    private Engine engine;
    private SettingsService settings;

    @BeforeEach
    void resolveLinks() throws IOException {
        root = temporary.toRealPath();
    }

    @AfterEach
    void closeEngine() throws Exception {
        engine.close();
    }

    @ParameterizedTest
    @EnumSource(DestinationType.class)
    void aRenamedFolderIsAcceptedAndItsBackupsWorkAsBefore(DestinationType type) throws Exception {
        Path drive = Files.createDirectory(root.resolve("D"));
        start(in(type, drive.resolve("Backups")));
        TestWorld world = TestWorld.create(engine, "Travelling");
        Map<String, byte[]> backedUp = world.files();
        BackupId backup = backUp(world);
        Files.move(drive, root.resolve("E"));

        save(in(type, root.resolve("E/Backups")));

        assertFalse(Files.exists(drive), "nothing was created at the old path");
        assertEquals(1, engine.records(world.id()).size());
        BackupResult verified = await(state().recovery().verifyBackup(backup, ProgressListener.NO_OP));
        assertEquals(VerificationStatus.VERIFIED, copy(verified, type).verificationStatus(), verified.toString());
        assertSameFiles(backedUp, restore(backup));
        BackupId next = backUp(world);
        assertEquals(BackupStatus.SUCCESS, delete(backup).status());
        assertEquals(List.of(next), listed(world));
    }

    @Test
    void aGitFolderThatLacksAListedBackupIsRefusedUntilItsRepositoryIsCopied() throws Exception {
        start(in(DestinationType.GIT, root.resolve("old")));
        TestWorld first = TestWorld.create(engine, "Plains");
        TestWorld second = TestWorld.create(engine, "Desert");
        backUp(first);
        BackupId missing = backUp(second);
        String repository = second.id() + ".git";
        Path copied = Files.createDirectory(root.resolve("new"));
        copyTree(root.resolve("old").resolve(first.id() + ".git"), copied.resolve(first.id() + ".git"));

        String refusal = refusal(in(DestinationType.GIT, copied));

        assertTrue(refusal.contains("1 of the 2") && refusal.contains("Desert") && refusal.contains(repository), refusal);
        assertFalse(refusal.contains("Plains"), refusal);
        assertEquals(root.resolve("old"), state().storagePaths().gitRepository());
        copyTree(root.resolve("old").resolve(repository), copied.resolve(repository));
        save(in(DestinationType.GIT, copied));
        assertSameFiles(second.files(), restore(missing));
    }

    @Test
    void anArchiveThatWasCopiedOnlyInPartIsNotThere() throws Exception {
        start(in(DestinationType.ZIP, root.resolve("old")));
        TestWorld world = TestWorld.create(engine, "Copied");
        BackupId backup = backUp(world);
        String artifact = copy(engine.records(world.id()).getFirst().result(), DestinationType.ZIP).artifactId().orElseThrow();
        Path whole = root.resolve("old").resolve(artifact);
        Path part = root.resolve("new").resolve(artifact);
        Files.createDirectories(part.getParent());
        byte[] bytes = Files.readAllBytes(whole);
        Files.write(part, Arrays.copyOf(bytes, bytes.length / 2));

        String refusal = refusal(in(DestinationType.ZIP, root.resolve("new")));

        assertTrue(refusal.contains("none of the 1") && refusal.contains("Copied"), refusal);
        Files.write(part, bytes);
        save(in(DestinationType.ZIP, root.resolve("new")));
        assertSameFiles(world.files(), restore(backup));

        Files.write(part, Arrays.copyOf(bytes, bytes.length / 2));
        save(in(DestinationType.ZIP, root.resolve("old")));
        assertSameFiles(world.files(), restore(backup));
    }

    /** Cleanup keeps such a backup listed: its local copy is gone by design, so no folder can hold it. */
    @Test
    void aBackupThatIsOnlyOnTheRemoteDoesNotHoldTheGitFolder() throws Exception {
        TestWorld world = TestWorld.create(Files.createDirectory(root.resolve("saves")), "Uploaded");
        WorldArchiveConfig base = withRemote(world, GitCli.bareRepository(root.resolve("remote.git")));
        start(base.withGit(base.git().withRepository(Optional.of(root.resolve("old")))));
        BackupId uploaded = backUp(world);
        await(state().git().deleteLocalSnapshot(world.id(), uploaded));
        clock.advance(Duration.ofMinutes(5));
        backUp(world);
        Files.move(root.resolve("old"), root.resolve("new"));

        save(base.withGit(base.git().withRepository(Optional.of(root.resolve("new")))));

        assertEquals(2, listed(world).size());
        assertSameFiles(world.files(), restore(uploaded));
    }

    /** After a reset, a new backup made the default folder, so only the missing file shows that it is the wrong one. */
    @ParameterizedTest
    @EnumSource(DestinationType.class)
    void aDeleteThatFindsNoFileSaysSoAndTheBackupComesBackWithItsFolder(DestinationType type) throws Exception {
        WorldArchiveConfig chosen = in(type, root.resolve("chosen"));
        start(chosen);
        TestWorld world = TestWorld.create(engine, "Elsewhere");
        BackupId old = backUp(world);
        engine.close();
        start(Engine.onlyDestination(type));
        BackupId recent = backUp(world);

        BackupResult notFound = delete(old);

        assertEquals(DestinationStatus.SKIPPED, copy(notFound, type).status(), notFound.toString());
        assertTrue(copy(notFound, type).message().orElseThrow().contains("nothing was deleted"), notFound.toString());
        assertEquals(List.of(recent), listed(world));
        assertEquals(Set.of(), new FileBackupDeletionRegistry(engine.storage.resolve("deleted-backups.txt")).marked());
        assertEquals(BackupStatus.SUCCESS, delete(recent).status());
        save(chosen);
        assertEquals(List.of(old), listed(world));
        assertSameFiles(world.files(), restore(old));
    }

    /** After lost settings and before the first new backup, the default Git folder does not exist. */
    @Test
    void aDeleteFailsWhileTheDefaultGitFolderDoesNotExist() throws Exception {
        start(in(DestinationType.GIT, root.resolve("chosen")));
        TestWorld world = TestWorld.create(engine, "Elsewhere");
        BackupId backup = backUp(world);
        engine.close();
        start(Engine.onlyDestination(DestinationType.GIT));

        BackupResult refused = delete(backup);

        assertEquals(BackupStatus.FAILED, refused.status(), refused.toString());
        assertEquals(List.of(backup), listed(world));
        assertFalse(Files.exists(engine.paths.gitRepository()), "nothing was created in place of the missing folder");
        save(in(DestinationType.GIT, root.resolve("chosen")));
        assertEquals(BackupStatus.SUCCESS, delete(backup).status());
    }

    @Test
    void aDeleteOfAnUploadedBackupNeverHidesTheCopyInTheOldFolder() throws Exception {
        Path remote = GitCli.bareRepository(root.resolve("remote.git"));
        TestWorld world = TestWorld.create(Files.createDirectory(root.resolve("saves")), "Uploaded");
        WorldArchiveConfig lost = withRemote(world, remote);
        WorldArchiveConfig chosen = lost.withGit(lost.git().withRepository(Optional.of(root.resolve("chosen"))));
        start(chosen);
        BackupId backup = backUp(world);
        engine.close();
        start(lost);
        Path defaultFolder = engine.paths.gitRepository();
        assertFalse(Files.exists(defaultFolder));

        BackupResult refused = delete(backup);

        assertEquals(BackupStatus.FAILED, refused.status(), refused.toString());
        assertFalse(Files.exists(defaultFolder), "nothing was created in place of the missing folder");
        assertEquals(Set.of(backup), GitCli.remoteBranches(remote).keySet());

        BackupId recent = backUp(world);
        BackupResult onlyThere = delete(backup);
        assertEquals(BackupStatus.SUCCESS, onlyThere.status(), onlyThere.toString());
        assertTrue(copy(onlyThere, DestinationType.GIT).message().orElseThrow().contains("No copy was in the Git folder"));
        delete(recent);
        save(chosen);
        assertEquals(List.of(backup), listed(world));
        assertSameFiles(world.files(), restore(backup));
    }

    /** The delete also notes that the uploaded copy stays, but its local copy was there and is gone. */
    @Test
    void aBackupThatWasDeletedHereDoesNotComeBackWithAnotherFolderThatHoldsACopy() throws Exception {
        TestWorld world = TestWorld.create(Files.createDirectory(root.resolve("saves")), "Uploaded");
        WorldArchiveConfig base = withRemote(world, GitCli.bareRepository(root.resolve("remote.git")));
        start(base.withGit(base.git().withRepository(Optional.of(root.resolve("chosen")))));
        BackupId backup = backUp(world);
        copyTree(root.resolve("chosen"), root.resolve("copied"));
        save(in(DestinationType.GIT, root.resolve("chosen")));

        BackupResult deleted = delete(backup);

        assertEquals(BackupStatus.SUCCESS, deleted.status(), deleted.toString());
        assertTrue(copy(deleted, DestinationType.GIT).message().orElseThrow().contains("not deleted there"));
        save(in(DestinationType.GIT, root.resolve("copied")));
        assertEquals(List.of(), listed(world));
    }

    private static WorldArchiveConfig withRemote(TestWorld world, Path remote) {
        return Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults()));
    }

    /** The settings file, the guard and the listener work as in the game. */
    private void start(WorldArchiveConfig config) throws Exception {
        Files.deleteIfExists(root.resolve("config/worldarchive.json"));
        for (Path folder : config.destinations()) {
            Files.createDirectories(folder);
        }
        engine = new Engine(root, clock, config, SourceCaptureObserver.NONE);
        Files.createDirectories(engine.saves);
        settings = new SettingsService(
                new WorldArchiveConfigStore(root.resolve("config/worldarchive.json"), new DefaultDestinations(engine.storage)),
                engine.saves, new WorldIdentityStore(), Runnable::run, clock);
        await(settings.update(_ -> config));
        settings.addConfigurationGuard(engine.graph::admitSettingsChange);
    }

    private void save(WorldArchiveConfig config) throws Exception {
        WorldArchiveConfig saved = await(settings.update(_ -> config));
        RuntimeState before = state();
        await(engine.graph.prime(Optional.of(before), engine.graph.install(saved).orElseThrow()));
    }

    private String refusal(WorldArchiveConfig config) {
        return assertThrows(ExecutionException.class, () -> save(config)).getCause().getMessage();
    }

    private static WorldArchiveConfig in(DestinationType type, Path folder) {
        WorldArchiveConfig config = Engine.onlyDestination(type);
        return type == DestinationType.GIT
                ? config.withGit(config.git().withRepository(Optional.of(folder)))
                : config.withZip(config.zip().withDestination(Optional.of(folder)));
    }

    private RuntimeState state() {
        return engine.graph.current().orElseThrow();
    }

    private BackupId backUp(TestWorld world) throws Exception {
        clock.advance(Duration.ofMinutes(5));
        BackupResult result = await(state().coordinator().createBackup(
                new CreateBackupRequest(
                        world.id(), world.path(), world.name(), Optional.empty(), BackupTrigger.MANUAL),
                ProgressListener.NO_OP));
        assertEquals(BackupStatus.SUCCESS, result.status(), result.toString());
        return result.backupId();
    }

    private BackupResult delete(BackupId backup) throws Exception {
        return await(state().recovery().deleteBackups(
                List.of(engine.confirmedDelete(backup)), ProgressListener.NO_OP)).getFirst();
    }

    private Path restore(BackupId backup) throws Exception {
        return await(state().recovery().restoreBackup(
                new RestoreBackupRequest(backup, engine.saves, "Restored"), ProgressListener.NO_OP)).restoredWorldDirectory();
    }

    private List<BackupId> listed(TestWorld world) throws IOException {
        return engine.records(world.id()).stream().map(record -> record.manifest().backupId()).toList();
    }

    private static DestinationResult copy(BackupResult result, DestinationType type) {
        return result.destination(type).orElseThrow();
    }

    private static void copyTree(Path source, Path target) throws IOException {
        try (Stream<Path> paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Files.copy(path, target.resolve(source.relativize(path).toString()));
            }
        }
    }
}
