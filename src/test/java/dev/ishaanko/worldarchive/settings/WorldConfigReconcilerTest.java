package dev.ishaanko.worldarchive.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.settings.WorldConfigReconciler.DiscoveredWorld;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class WorldConfigReconcilerTest {
    private static final Path SAVES = Path.of("saves").toAbsolutePath();

    @Test
    void settingsFollowTheIdentityNotTheFolderName() {
        WorldId worldId = WorldId.create();
        Path old = SAVES.resolve("old-name");
        WorldConfig stored = WorldConfig.defaults(worldId, old)
                .withEnabled(false)
                .withRemoteUrl(Optional.of("https://example.invalid/forever-world.git"));
        Path moved = SAVES.resolve("new-name");

        var renamed = WorldConfigReconciler.reconcile(List.of(stored), List.of(new DiscoveredWorld(moved, worldId)));
        assertEquals(List.of(stored.withPath(moved)), renamed.worlds());
        assertTrue(renamed.notices().isEmpty());

        WorldId replacement = WorldId.create();
        var replaced = WorldConfigReconciler.reconcile(List.of(stored), List.of(new DiscoveredWorld(old, replacement)));
        assertEquals(List.of(WorldConfig.defaults(replacement, old)), replaced.worlds());
        assertEquals(List.of(new WorldNotice.IdentityReplaced(old)), replaced.notices());
    }

    @Test
    void copiesOfAnUnknownWorldAreLeftOutAndReported() {
        WorldId worldId = WorldId.create();
        Path first = SAVES.resolve("World");
        Path second = SAVES.resolve("A copy of World");
        var found = List.of(new DiscoveredWorld(first, worldId), new DiscoveredWorld(second, worldId));

        var reconciliation = WorldConfigReconciler.reconcile(List.of(), found);

        assertTrue(WorldConfigReconciler.copies(List.of(), found).isEmpty());
        assertTrue(reconciliation.worlds().isEmpty());
        assertEquals(List.of(new WorldNotice.SharedIdentity(List.of(first, second))), reconciliation.notices());
    }
}
