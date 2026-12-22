package dev.ishaanko.worldarchive.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.core.BackupBackend;
import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.core.CreateBackupRequest;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RuntimeDestinationSelectorTest {
    private final WorldId worldId = WorldId.create();

    @TempDir
    Path folder;

    @Test
    void zipStaysAvailableUntilGitToolsPassTheirCheck() {
        RuntimeDestinationSelector selector = selector(WorldArchiveConfig.defaults());
        CreateBackupRequest request = request("world", BackupTrigger.MANUAL);

        for (RuntimeDestinationSelector.GitTools tools : RuntimeDestinationSelector.GitTools.values()) {
            selector.gitTools(tools);
            boolean available = tools == RuntimeDestinationSelector.GitTools.AVAILABLE;
            assertEquals(available ? List.of(DestinationType.GIT, DestinationType.ZIP) : List.of(DestinationType.ZIP),
                    types(selector.select(request)), tools.name());
            assertTrue(selector.hasConfiguredDestination(request));
            assertEquals(tools == RuntimeDestinationSelector.GitTools.MISSING
                    || tools == RuntimeDestinationSelector.GitTools.CHECK_FAILED, selector.warning().isPresent());
        }
    }

    @Test
    void theSettingsCanTurnATriggerOrAWorldOffAndBindAWorldToItsFolder() {
        WorldArchiveConfig defaults = WorldArchiveConfig.defaults();
        WorldConfig world = WorldConfig.defaults(worldId, folder.resolve("world"));
        RuntimeDestinationSelector off = selector(defaults.withWorlds(List.of(world.withEnabled(false))));

        assertEquals(List.of(), selector(defaults).select(request("world", BackupTrigger.SCHEDULED)));
        assertEquals(List.of(), off.select(request("world", BackupTrigger.MANUAL)));
        assertThrows(IllegalArgumentException.class, () ->
                selector(defaults.withWorlds(List.of(world))).select(request("copy", BackupTrigger.MANUAL)));
    }

    private static RuntimeDestinationSelector selector(WorldArchiveConfig config) {
        return new RuntimeDestinationSelector(
                config, List.of(backend(DestinationType.GIT), backend(DestinationType.ZIP)));
    }

    private CreateBackupRequest request(String world, BackupTrigger trigger) {
        return new CreateBackupRequest(worldId, folder.resolve(world), "World", Optional.empty(), trigger);
    }

    private static List<DestinationType> types(List<BackupBackend> backends) {
        return backends.stream().map(BackupBackend::destinationType).toList();
    }

    private static BackupBackend backend(DestinationType destination) {
        return new BackupBackend() {
            @Override
            public DestinationType destinationType() {
                return destination;
            }

            @Override
            public DestinationResult createBackup(
                    BackupCapture capture,
                    ProgressListener progressListener) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
