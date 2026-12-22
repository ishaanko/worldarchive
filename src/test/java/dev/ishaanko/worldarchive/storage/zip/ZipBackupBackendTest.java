package dev.ishaanko.worldarchive.storage.zip;

import static dev.ishaanko.worldarchive.storage.zip.ZipTestFixtures.CREATED_AT;
import static dev.ishaanko.worldarchive.storage.zip.ZipTestFixtures.capture;
import static dev.ishaanko.worldarchive.storage.zip.ZipTestFixtures.files;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.core.WorldInventory;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ZipBackupBackendTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void aCaptureThatDoesNotMatchItsManifestFailsWithAPlainMessage() throws Exception {
        Path world = ZipTestFixtures.world(temporaryDirectory.resolve("world"), files("level.dat", "unexpected file"));
        BackupCapture capture = capture(world, WorldId.create(), CREATED_AT);
        BackupCapture stale = new BackupCapture(world, capture.manifest(), WorldInventory.create(List.of()));
        ZipBackupBackend backend = new ZipBackupBackend(worldId -> store("archives"));

        DestinationResult result = backend.createBackup(stale, progress -> {
        });

        assertEquals(DestinationStatus.FAILED, result.status());
        assertEquals(
                "The prepared copy of the world does not match its backup manifest. Try the backup again.",
                result.message().orElseThrow());
        assertFalse(Files.exists(temporaryDirectory.resolve("archives")));
    }

    private ZipBackupStore store(String name) {
        return new ZipBackupStore(temporaryDirectory.resolve(name), FolderOrigin.DEFAULT);
    }
}
