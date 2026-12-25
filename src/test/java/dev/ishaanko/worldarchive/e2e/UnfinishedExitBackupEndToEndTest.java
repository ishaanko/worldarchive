package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.runtime.Notice;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The game ends after a world exit backup copied the world, and the next start finishes the backup from the copy. */
class UnfinishedExitBackupEndToEndTest {
    private static final Instant EXIT = Instant.parse("2026-09-01T12:00:00Z");
    private static final Instant NEXT_START = EXIT.plusSeconds(3_600);
    private static final List<String> INTERRUPTED = List.of("exit_interrupted");

    @TempDir
    Path root;

    private TestWorld world;
    private Map<String, byte[]> atExit;
    private ExitBackupGame game;

    @BeforeEach
    void createWorld() throws IOException {
        world = TestWorld.create(root.resolve("saves"), "Left");
        Files.createDirectories(world.path().resolve("data/empty"));
        atExit = world.files();
    }

    @AfterEach
    void closeGame() throws Exception {
        if (game != null) {
            game.close();
        }
    }

    @ParameterizedTest
    @EnumSource(DestinationType.class)
    void theNextStartFinishesTheBackupFromTheCopyAndNotFromTheWorld(DestinationType destination) throws Exception {
        WorldArchiveConfig config = Engine.onlyDestination(destination);
        endTheGameBeforeAnyDestination(config);
        world.write("level.dat", TestWorld.bytes(4_096, 77));

        play(config, NEXT_START).finishUnfinished();

        assertEquals(List.of("finish_done"), outcomes());
        BackupRecord backup = onlyBackup();
        assertEquals(BackupStatus.SUCCESS, backup.result().status());
        assertEquals(BackupTrigger.WORLD_EXIT, backup.manifest().trigger());
        assertEquals(EXIT, backup.manifest().createdAt());
        Path restored = restore(backup.manifest().backupId());
        TestWorld.assertSameFiles(atExit, restored);
        assertEquals(destination == DestinationType.ZIP, Files.isDirectory(restored.resolve("data/empty")));
        assertNoCopyIsLeft();
    }

    @Test
    void aBackupThatIsFinishedAfterANewerOneStaysTheOlderOne() throws Exception {
        Path remote = GitCli.bareRepository(root.resolve("remote.git"));
        WorldArchiveConfig config = GitCli.remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP);
        endTheGameBeforeAnyDestination(config);
        world.write("level.dat", TestWorld.bytes(4_096, 77));
        play(config, NEXT_START);
        BackupId newer = game.engine.backupNow(world, BackupTrigger.MANUAL).backupId();

        game.finishUnfinished();
        BackupId next = game.engine.backupNow(world, BackupTrigger.MANUAL).backupId();

        assertEquals(List.of("finish_done"), outcomes());
        List<BackupRecord> records = game.engine.records(world.id());
        assertEquals(3, records.size());
        BackupRecord finished = records.getLast();
        assertEquals(EXIT, finished.manifest().createdAt());
        assertEquals(SyncStatus.SYNCED, finished.result().destinations().getFirst().syncStatus());
        assertTrue(GitCli.remoteBranches(remote).containsKey(finished.manifest().backupId()));
        String main = GitCli.remoteMain(remote);
        assertTrue(List.of(newer, next).stream()
                .anyMatch(backup -> main.equals(gitCommit(remote, backup))), "main went back to the older backup");
        assertEquals(0, game.engine.catalog.find(next).orElseThrow().manifest().changedFileCount());
    }

    /** The game was killed after both copies were made and before the backup was listed; then one copy was lost. */
    @ParameterizedTest
    @EnumSource(DestinationType.class)
    void aDestinationThatFinishedBeforeTheEndIsNotWrittenAgain(DestinationType missing) throws Exception {
        killTheGameWhenBothCopiesAreMade(Engine.defaultConfig());
        Files.delete(game.engine.catalogFile());
        BackupId backupId = BackupId.parse(onlyArchive().getFileName().toString().replaceAll(".* - |\\.zip", ""));
        if (missing == DestinationType.ZIP) {
            Files.delete(onlyArchive());
        } else {
            GitCli.git(game.engine.git.repositoryFor(world.id()),
                    "update-ref", "-d", "refs/heads/worldarchive/" + world.id() + "/" + backupId);
        }

        play(Engine.defaultConfig(), NEXT_START).finishUnfinished();

        assertEquals(List.of("finish_done"), outcomes());
        BackupRecord backup = onlyBackup();
        assertEquals(backupId, backup.manifest().backupId());
        assertEquals(2, backup.result().destinations().size());
        assertEquals(BackupStatus.SUCCESS, backup.result().status());
        assertTrue(Files.isRegularFile(onlyArchive()));
        TestWorld.assertSameFiles(atExit, restore(backupId));
        assertNoCopyIsLeft();
    }

    @ParameterizedTest
    @EnumSource(Damage.class)
    void anIncompleteOrDamagedCopyMakesNoBackup(Damage damage) throws Exception {
        endTheGameBeforeAnyDestination(Engine.defaultConfig());
        try (Stream<Path> captured = Files.walk(game.engine.storage.resolve("capture-temp"))) {
            damage.apply(captured.toList());
        }

        play(Engine.defaultConfig(), NEXT_START).finishUnfinished();

        assertEquals(INTERRUPTED, outcomes());
        assertEquals(List.of(), game.engine.records(world.id()));
        assertNoCopyIsLeft();
    }

    @Test
    void aCancelledBackupStaysCancelledWhenTheGameIsKilledRightAfterTheClick() throws Exception {
        play(Engine.defaultConfig(), EXIT).leaveAndHoldAt(world, OperationPhase.WRITING);
        game.cancel();
        Path killed = copyOfCaptures();
        game.close();
        bringBackCaptures(killed);

        play(Engine.defaultConfig(), NEXT_START).finishUnfinished();

        assertEquals(List.of(), outcomes());
        assertEquals(List.of(), game.engine.records(world.id()));
        assertNoCopyIsLeft();
    }

    /** The backup list names the copies that were finished, and the player deletes the backup between two tries. */
    @Test
    void aBackupThatThePlayerDeletesIsNotFinished() throws Exception {
        killTheGameWhenBothCopiesAreMade(Engine.defaultConfig());
        play(Engine.defaultConfig(new WorldConfig(
                world.id(), false, world.path(), Optional.empty(), Optional.empty(), StoragePolicy.defaults())), NEXT_START)
                .finishUnfinished();
        assertEquals(List.of("finish_later"), outcomes());
        game.engine.delete(onlyBackup().manifest().backupId(), ProgressListener.NO_OP);
        game.close();

        play(Engine.defaultConfig(), NEXT_START).finishUnfinished();

        assertEquals(List.of(), outcomes());
        assertEquals(List.of(), game.engine.records(world.id()));
        assertNoCopyIsLeft();
    }

    @Test
    void aListedCopyOnADriveThatIsAwayStaysListed() throws Exception {
        Path drive = Files.createDirectory(root.resolve("drive"));
        WorldArchiveConfig defaults = Engine.defaultConfig();
        WorldArchiveConfig config = defaults.withZip(defaults.zip().withDestination(Optional.of(drive)));
        killTheGameWhenBothCopiesAreMade(config);
        Path away = Files.move(drive, root.resolve("away"));

        play(config, NEXT_START).finishUnfinished();
        Files.move(away, drive);

        assertEquals(List.of("exit_warnings"), outcomes());
        BackupRecord backup = onlyBackup();
        assertTrue(backup.result().destination(DestinationType.GIT).orElseThrow().isDurable());
        assertTrue(backup.result().destination(DestinationType.ZIP).orElseThrow().isDurable());
    }

    @Test
    void threeStartsTryAndThenTheCopyIsRemoved() throws Exception {
        WorldArchiveConfig defaults = Engine.onlyDestination(DestinationType.ZIP);
        WorldArchiveConfig away =
                defaults.withZip(defaults.zip().withDestination(Optional.of(root.resolve("unplugged drive"))));
        endTheGameBeforeAnyDestination(away);

        for (String outcome : List.of("finish_later", "finish_later", "exit_not_made")) {
            play(away, NEXT_START).finishUnfinished();
            assertEquals(List.of(outcome), outcomes());
            game.close();
        }

        assertNoCopyIsLeft();
    }

    @Test
    void aKilledGameLeavesABackupThatTheNextStartFinishes() throws Exception {
        Process killed = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                ExitBackupGame.class.getName(), root.toString(), world.name())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        try (BufferedReader output = new BufferedReader(
                new InputStreamReader(killed.getInputStream(), StandardCharsets.UTF_8))) {
            assertEquals("left", output.readLine());
            while (completeRecords().isEmpty() && killed.isAlive()) {
                Thread.onSpinWait();
            }
        } finally {
            killed.destroyForcibly().waitFor();
        }

        play(Engine.defaultConfig(), Instant.now()).finishUnfinished();

        BackupRecord backup = onlyBackup();
        assertEquals(BackupStatus.SUCCESS, backup.result().status());
        assertEquals(2, backup.result().destinations().size());
        TestWorld.assertSameFiles(atExit, restore(backup.manifest().backupId()));
        assertNoCopyIsLeft();
    }

    private enum Damage {
        NEVER_COMPLETE {
            @Override
            void apply(List<Path> captured) throws IOException {
                Files.write(named(captured, ".*\\.exit-0"), new byte[0]);
            }
        },
        TRUNCATED_RECORD {
            @Override
            void apply(List<Path> captured) throws IOException {
                Path record = named(captured, ".*\\.exit-0");
                byte[] bytes = Files.readAllBytes(record);
                Files.write(record, Arrays.copyOf(bytes, bytes.length - 100));
            }
        },
        CHANGED_FILE {
            @Override
            void apply(List<Path> captured) throws IOException {
                Files.write(named(captured, "r\\.0\\.0\\.mca"), new byte[256 * 1_024]);
            }
        },
        MISSING_FILE {
            @Override
            void apply(List<Path> captured) throws IOException {
                Files.delete(named(captured, "level\\.dat"));
            }
        },
        MISSING_FOLDER {
            @Override
            void apply(List<Path> captured) throws IOException {
                Files.delete(named(captured, "empty"));
            }
        };

        abstract void apply(List<Path> captured) throws IOException;

        private static Path named(List<Path> captured, String name) {
            return captured.stream().filter(path -> path.getFileName().toString().matches(name)).findFirst().orElseThrow();
        }
    }

    private void endTheGameBeforeAnyDestination(WorldArchiveConfig config) throws Exception {
        play(config, EXIT).leaveAndHoldAt(world, OperationPhase.WRITING);
        game.close();
    }

    /** The game that goes on here also lists the backup. */
    private void killTheGameWhenBothCopiesAreMade(WorldArchiveConfig config) throws Exception {
        play(config, EXIT).leaveAndHoldAt(world, OperationPhase.PUBLISHING);
        Path killed = copyOfCaptures();
        game.close();
        bringBackCaptures(killed);
    }

    private ExitBackupGame play(WorldArchiveConfig config, Instant now) {
        game = new ExitBackupGame(root, config, now);
        return game;
    }

    private List<String> outcomes() {
        return game.outcomes.stream().map(Notice::key).map(key -> key.substring(key.lastIndexOf('.') + 1)).toList();
    }

    private BackupRecord onlyBackup() throws IOException {
        List<BackupRecord> records = game.engine.records(world.id());
        assertEquals(1, records.size(), records.toString());
        return records.getFirst();
    }

    private Path onlyArchive() throws IOException {
        try (Stream<Path> files = Files.list(game.engine.zipFolder(world.id()).resolve(world.id().toString()))) {
            List<Path> archives = files.filter(file -> file.toString().endsWith(".zip")).toList();
            assertEquals(1, archives.size(), archives.toString());
            return archives.getFirst();
        }
    }

    private Path restore(BackupId backupId) throws Exception {
        return await(game.engine.recovery.restoreBackup(
                new RestoreBackupRequest(backupId, game.engine.saves, "Restored"), ProgressListener.NO_OP))
                .restoredWorldDirectory();
    }

    private static String gitCommit(Path remote, BackupId backup) {
        try {
            return GitCli.remoteBranches(remote).get(backup);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** What a kill at this moment leaves behind, kept outside while the game that goes on here cleans up. */
    private Path copyOfCaptures() throws IOException {
        Path captures = game.engine.storage.resolve("capture-temp");
        Path copy = root.resolve("killed");
        try (Stream<Path> files = Files.walk(captures)) {
            for (Path file : files.filter(path -> !path.toString().endsWith(".lock")).toList()) {
                Files.copy(file, copy.resolve(captures.relativize(file).toString()));
            }
        }
        return copy;
    }

    private void bringBackCaptures(Path copy) throws IOException {
        Path captures = game.engine.storage.resolve("capture-temp");
        try (Stream<Path> owners = Files.list(copy)) {
            for (Path owner : owners.toList()) {
                Files.move(owner, captures.resolve(owner.getFileName()));
            }
        }
        ExitBackupGame.abandonCaptures(captures);
    }

    private List<Path> completeRecords() throws IOException {
        Path captures = root.resolve("worldarchive/capture-temp");
        if (!Files.isDirectory(captures)) {
            return List.of();
        }
        try (Stream<Path> files = Files.find(captures, 2, (file, attributes) ->
                file.toString().endsWith(".exit-0") && attributes.size() > 0)) {
            return files.toList();
        }
    }

    private void assertNoCopyIsLeft() throws IOException {
        try (Stream<Path> files = Files.walk(root.resolve("worldarchive/capture-temp"))) {
            assertEquals(List.of(), files.filter(Files::isRegularFile)
                    .filter(file -> !file.toString().endsWith(".lock"))
                    .toList());
        }
    }
}
