package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.ishaanko.worldarchive.config.DefaultDestinations;
import dev.ishaanko.worldarchive.config.TriggerConfig;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldArchiveConfigStore;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.config.WorldIdentityStore;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.settings.SettingsService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A player deletes a world and makes a new one in a folder of the same name, with the real settings file. */
class ReplacedWorldEndToEndTest {
    private static final String REMOTE = "https://example.invalid/player/world.git";

    @TempDir
    Path root;

    @Test
    void theDeletedWorldKeepsItsZipFolderAndRemote() throws Exception {
        Path zipFolder = Files.createDirectory(root.resolve("usb")).toRealPath();
        TestWorld deleted = TestWorld.create(Files.createDirectory(root.resolve("saves")), "New World");
        var clock = new Engine.TestClock(Instant.parse("2026-09-22T15:45:00Z"));
        SettingsService settings = settings(clock);
        await(settings.load());
        WorldArchiveConfig saved = await(settings.update(config -> new WorldArchiveConfig(
                config.triggers(),
                Engine.onlyDestination(DestinationType.ZIP).git(),
                config.zip(),
                List.of(config.world(deleted.id()).orElseThrow()
                        .withZipDestination(Optional.of(zipFolder))
                        .withRemoteUrl(Optional.of(REMOTE))))));

        try (Engine engine = new Engine(root, clock, saved, SourceCaptureObserver.NONE)) {
            settings.addConfigurationGuard(engine.graph::admitSettingsChange);
            BackupResult backup = engine.backupNow(deleted, BackupTrigger.MANUAL);
            deleteFolder(deleted.path());
            TestWorld created = TestWorld.create(engine, "New World");
            assertNotEquals(deleted.id(), created.id());

            await(settings.registerWorld(created.id(), created.path().toRealPath()));
            await(settings.saveSettings(config -> new WorldArchiveConfig(
                    new TriggerConfig(true, true, true, 45), config.git(), config.zip(), config.worlds())));

            WorldArchiveConfig reloaded = await(settings(clock).load());
            assertEquals(45, reloaded.triggers().scheduleIntervalMinutes());
            assertEquals(WorldConfig.defaults(created.id(), created.path().toRealPath()),
                    reloaded.world(created.id()).orElseThrow());
            WorldConfig kept = reloaded.world(deleted.id()).orElseThrow();
            assertEquals(Optional.of(zipFolder), kept.zipDestination());
            assertEquals(Optional.of(REMOTE), kept.remoteUrl());
            BackupResult verified = await(engine.graph.install(reloaded).orElseThrow().recovery()
                    .verifyBackup(backup.backupId(), ProgressListener.NO_OP));
            assertEquals(VerificationStatus.VERIFIED, verified.destinations().getFirst().verificationStatus());
        }
    }

    private SettingsService settings(Engine.TestClock clock) {
        var store = new WorldArchiveConfigStore(
                root.resolve("config/worldarchive.json"), new DefaultDestinations(root.resolve("worldarchive")));
        return new SettingsService(store, root.resolve("saves"), new WorldIdentityStore(), Runnable::run, clock);
    }

    private static void deleteFolder(Path folder) throws Exception {
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }
}
