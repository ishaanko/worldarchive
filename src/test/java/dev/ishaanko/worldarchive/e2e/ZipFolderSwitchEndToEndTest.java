package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.TestWorld.assertSameFiles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The settings were lost, so they name the default ZIP folder while the listed backups are in the folder used before. */
class ZipFolderSwitchEndToEndTest {
    private final Engine.TestClock clock = new Engine.TestClock(Instant.parse("2026-09-01T12:00:00Z"));
    private final WorldArchiveConfig lost = Engine.onlyDestination(DestinationType.ZIP);

    @TempDir
    Path root;

    private WorldArchiveConfig chosen;
    private Engine engine;
    private TestWorld world;
    private Map<String, byte[]> backedUp;
    private BackupResult backup;

    @BeforeEach
    void backUpToAChosenFolderAndLoseTheSettings() throws Exception {
        Path folder = Files.createDirectories(root.resolve("chosen"));
        chosen = lost.withZip(lost.zip().withDestination(Optional.of(folder)));
        engine = start(chosen);
        world = TestWorld.create(engine, "Elsewhere");
        backedUp = world.files();
        backup = engine.backupNow(world, BackupTrigger.MANUAL);
        engine.close();
        engine = start(lost);
    }

    @AfterEach
    void closeEngine() throws Exception {
        engine.close();
    }

    @Test
    void theFolderThatHoldsTheListedBackupsCanBeChosenAgain() throws Exception {
        List<String> before = filesUnder(root);

        engine.graph.admitSettingsChange(chosen).run();

        assertEquals(before, filesUnder(root));
        engine.close();
        engine = start(chosen);
        Path restored = await(engine.recovery.restoreBackup(
                new RestoreBackupRequest(backup.backupId(), engine.saves, "Restored"),
                ProgressListener.NO_OP)).restoredWorldDirectory();
        assertSameFiles(backedUp, restored);
        assertEquals(BackupStatus.SUCCESS, engine.delete(backup.backupId(), ProgressListener.NO_OP).status());
    }

    @Test
    void aFolderThatHoldsOnlySomeOfTheListedBackupsIsRefusedUntilTheRestAreCopied() throws Exception {
        clock.advance(Duration.ofMinutes(5));
        BackupResult newer = engine.backupNow(world, BackupTrigger.MANUAL);
        String artifact = newer.destination(DestinationType.ZIP).orElseThrow().artifactId().orElseThrow();
        Path missing = root.resolve("chosen").resolve(artifact);
        List<String> before = filesUnder(root);

        String refusal = assertThrows(IllegalArgumentException.class,
                () -> engine.graph.admitSettingsChange(chosen)).getMessage();

        assertTrue(refusal.contains("1 of the 2") && refusal.contains(world.id().toString()), refusal);
        assertEquals(before, filesUnder(root));
        Files.copy(engine.zipFolder(world.id()).resolve(artifact), missing);
        engine.graph.admitSettingsChange(chosen).run();
    }

    private Engine start(WorldArchiveConfig config) {
        return new Engine(root, clock, config, SourceCaptureObserver.NONE);
    }

    private static List<String> filesUnder(Path folder) throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            return files.map(Path::toString).sorted().toList();
        }
    }
}
