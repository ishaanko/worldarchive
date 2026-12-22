package dev.ishaanko.worldarchive.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.DefaultDestinations;
import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.TriggerConfig;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.WorldId;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettingsDraftTest {
    private final WorldId worldId = WorldId.create();

    @TempDir
    Path temporaryDirectory;

    @Test
    void foldsGlobalGatesIntoEachDestinationAndDerivesTheGlobals() throws IOException {
        WorldArchiveConfig defaults = resolvedDefaults();
        SettingsDraft draft = SettingsDraft.from(new WorldArchiveConfig(
                new TriggerConfig(false, true, false, 45), defaults.git(), defaults.zip(), defaults.worlds()));
        assertFalse(draft.trigger(DestinationType.GIT, BackupTrigger.MANUAL));
        assertTrue(draft.trigger(DestinationType.GIT, BackupTrigger.WORLD_EXIT));

        draft.setTrigger(DestinationType.ZIP, BackupTrigger.MANUAL, true);
        draft.setTrigger(DestinationType.ZIP, BackupTrigger.WORLD_EXIT, false);
        draft.setTrigger(DestinationType.ZIP, BackupTrigger.SCHEDULED, true);
        WorldArchiveConfig config = draft.validate(List.of()).config().orElseThrow();

        assertEquals(new TriggerConfig(true, true, true, 45), config.triggers());
        assertFalse(config.git().triggers().manualEnabled());
        assertTrue(config.git().triggers().worldExitEnabled());
        assertTrue(config.zip().triggers().manualEnabled());
        assertFalse(config.zip().triggers().worldExitEnabled());
        assertTrue(config.zip().triggers().scheduledEnabled());
    }

    @Test
    void refusesUnusableDestinationsEvenWhileTheyAreOff() throws IOException {
        Path world = Files.createDirectory(temporaryDirectory.resolve("My World"));
        Path file = Files.writeString(temporaryDirectory.resolve("not-a-folder"), "data");
        SettingsDraft draft = draftWithWorld(world);
        draft.zipEnabled = false;
        draft.zipDestination = "\"" + world.resolve("backups") + "\"";
        draft.gitRepository = file.toString();

        SettingsValidation validation = draft.validate(List.of(world));

        assertTrue(validation.issue(SettingsField.ZIP_DESTINATION).orElseThrow().contains("must not be inside"));
        assertTrue(validation.issue(SettingsField.GIT_REPOSITORY).orElseThrow().contains("not a folder"));
    }

    @Test
    void acceptsPastedQuotedPathsAPaddedRemoteAndAFolderThatIsNotThereYet() throws IOException {
        Path world = Files.createDirectory(temporaryDirectory.resolve("world"));
        Path archives = Files.createDirectory(temporaryDirectory.resolve("Backups ünïcode"));
        SettingsDraft draft = draftWithWorld(world);
        draft.gitRepository = temporaryDirectory.resolve("unplugged-drive/git").toString();
        draft.zipDestination = " \"" + archives + "\" ";
        draft.gitLfsPatterns = "*.mca, *.dat, *.nbt";
        draft.world(worldId).remoteUrl = "https://example.com/user/world.git\n";

        WorldArchiveConfig config = draft.validate(List.of(world)).config().orElseThrow();

        assertEquals(Optional.of(archives.toRealPath()), config.zip().destination());
        assertEquals(List.of("*.mca", "*.dat", "*.nbt"), config.git().lfsPatterns());
        assertEquals(Optional.of("https://example.com/user/world.git"), config.worlds().getFirst().remoteUrl());
    }

    // A folder name can end in a space outside Windows; saving must not move backups out of it.
    @Test
    void keepsAFolderWhoseNameEndsInASpace() throws IOException {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path archives = Files.createDirectory(temporaryDirectory.resolve("archive "));
        SettingsDraft draft = draftWithWorld(temporaryDirectory.resolve("spaced-world"));
        draft.zipDestination = archives.toString();

        WorldArchiveConfig config = draft.validate(List.of()).config().orElseThrow();

        assertEquals(Optional.of(archives.toRealPath()), config.zip().destination());
    }

    @Test
    void refusesCredentialsAndKeepsEachWorldsProblemsApart() throws IOException {
        WorldId second = WorldId.create();
        SettingsDraft draft = SettingsDraft.from(resolvedDefaults().withWorlds(List.of(
                WorldConfig.defaults(worldId, temporaryDirectory.resolve("first")),
                WorldConfig.defaults(second, temporaryDirectory.resolve("second")))));
        draft.scheduleInterval = "0";
        draft.world(worldId).remoteUrl = "https://user:password@example.com/worlds.git";
        draft.setWorldZipOverride(second, true);
        draft.world(second).zipDestination = "relative/zips";

        SettingsValidation validation = draft.validate(List.of());

        assertFalse(validation.isValid());
        assertTrue(validation.issue(SettingsField.SCHEDULE_INTERVAL).isPresent());
        assertTrue(validation.issue(worldId, SettingsField.WORLD_REMOTE_URL).isPresent());
        assertTrue(validation.issue(worldId, SettingsField.WORLD_ZIP_DESTINATION).isEmpty());
        assertTrue(validation.issue(second, SettingsField.WORLD_ZIP_DESTINATION).isPresent());
        assertTrue(validation.issue(second, SettingsField.WORLD_REMOTE_URL).isEmpty());
        assertEquals(Set.of(worldId, second), validation.worldIssues().keySet());
    }

    @Test
    void defaultsKeepWhereBackupsAreAndSwitchEveryWorldBackOn() throws IOException {
        Path world = Files.createDirectory(temporaryDirectory.resolve("world"));
        Path customZips = Files.createDirectory(temporaryDirectory.resolve("custom-zips"));
        Path worldZips = Files.createDirectory(temporaryDirectory.resolve("world-zips"));
        WorldArchiveConfig defaults = resolvedDefaults();
        WorldArchiveConfig saved = new WorldArchiveConfig(
                new TriggerConfig(true, false, true, 90),
                defaults.git(),
                defaults.zip().withDestination(Optional.of(customZips)),
                List.of(new WorldConfig(worldId, false, world, Optional.of("https://example.com/w.git"),
                        Optional.of(worldZips), StoragePolicy.defaults())));

        WorldArchiveConfig reset = SettingsDraft.from(saved).withDefaults()
                .validate(List.of(world)).config().orElseThrow();

        assertEquals(TriggerConfig.defaults(), reset.triggers());
        assertEquals(Optional.of(customZips.toRealPath()), reset.zip().destination());
        WorldConfig resetWorld = reset.worlds().getFirst();
        assertTrue(resetWorld.enabled());
        assertEquals(Optional.of("https://example.com/w.git"), resetWorld.remoteUrl());
        assertEquals(Optional.of(worldZips.toRealPath()), resetWorld.zipDestination());
    }

    @Test
    void theZipBoxRemembersTheWorldFolderWhenItIsUnticked() throws IOException {
        SettingsDraft draft = draftWithWorld(temporaryDirectory.resolve("world"));
        String worldFolder = temporaryDirectory.resolve("world-zips").toString();

        draft.setWorldZipOverride(worldId, true);
        assertEquals(draft.zipDestination, draft.world(worldId).zipDestination);
        draft.world(worldId).zipDestination = worldFolder;
        draft.setWorldZipOverride(worldId, false);
        assertTrue(draft.validate(List.of()).config().orElseThrow().worlds().getFirst().zipDestination().isEmpty());
        draft.setWorldZipOverride(worldId, true);

        assertEquals(worldFolder, draft.world(worldId).zipDestination);
    }

    private WorldArchiveConfig resolvedDefaults() throws IOException {
        return new DefaultDestinations(temporaryDirectory.resolve("worldarchive"))
                .resolve(WorldArchiveConfig.defaults())
                .canonicalize();
    }

    private SettingsDraft draftWithWorld(Path world) throws IOException {
        return SettingsDraft.from(resolvedDefaults().withWorlds(List.of(WorldConfig.defaults(worldId, world))));
    }
}
