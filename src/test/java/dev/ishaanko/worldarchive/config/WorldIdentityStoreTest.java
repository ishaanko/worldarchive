package dev.ishaanko.worldarchive.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.model.WorldIdentity;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class WorldIdentityStoreTest {
    private final WorldIdentityStore store = new WorldIdentityStore();

    @TempDir
    Path temporaryDirectory;

    @Test
    void concurrentCreationGivesOneStoredIdentity() throws Exception {
        Path world = Files.createDirectory(temporaryDirectory.resolve("world"));
        assertTrue(store.loadExisting(world).isEmpty());
        assertFalse(Files.exists(world.resolve(".worldarchive")));
        List<Future<WorldId>> futures = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(8)) {
            for (int index = 0; index < 32; index++) {
                futures.add(executor.submit(() -> new WorldIdentityStore().loadOrCreate(world)));
            }
        }

        WorldId id = store.loadOrCreate(world);
        for (Future<WorldId> future : futures) {
            assertEquals(id, future.get());
        }
        assertEquals(id, store.loadExisting(world).orElseThrow().worldId());
        String stored = Files.readString(world.resolve(".worldarchive/world.json"), StandardCharsets.UTF_8);
        assertTrue(stored.contains("\"schemaVersion\": 1") && stored.contains(id.toString()), stored);
    }

    @Test
    void anUnreadableIdentityFailsWithoutReplacement() throws IOException {
        Path world = Files.createDirectory(temporaryDirectory.resolve("world"));
        Path identity = Files.createDirectory(world.resolve(".worldarchive")).resolve("world.json");
        for (String text : List.of("not-a-uuid", "{\"schemaVersion\":999,\"worldId\":\"" + WorldId.create() + "\"}")) {
            Files.writeString(identity, text, StandardCharsets.UTF_8);

            assertThrows(IOException.class, () -> store.loadOrCreate(world));
            assertEquals(text, Files.readString(identity, StandardCharsets.UTF_8));
        }
    }

    @Test
    void restoredCopyAlwaysReceivesFreshIdentityAndProvenance() throws IOException {
        Path source = Files.createDirectory(temporaryDirectory.resolve("source"));
        Path restored = Files.createDirectory(temporaryDirectory.resolve("restored"));
        WorldIdentity sourceIdentity = store.loadOrCreateIdentity(source);
        Files.createDirectory(restored.resolve(".worldarchive"));
        Files.copy(source.resolve(".worldarchive/world.json"), restored.resolve(".worldarchive/world.json"));
        BackupId sourceBackupId = BackupId.create();

        WorldIdentity restoredIdentity = store.createFreshRestoredCopyIdentity(restored, sourceBackupId);

        assertNotEquals(sourceIdentity.worldId(), restoredIdentity.worldId());
        assertEquals(sourceBackupId, restoredIdentity.sourceBackupId().orElseThrow());
        assertEquals(restoredIdentity, store.loadOrCreateIdentity(restored));
    }
}
