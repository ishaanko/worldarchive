package dev.ishaanko.worldarchive.storage.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.GoldenFixtures;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Formats that stored snapshots and remote backups depend on. */
class GitSnapshotManifestCodecTest {
    private static final String LABELED_SNAPSHOT_JSON = """
            {
              "storageFormatVersion": 1,
              "formatVersion": 1,
              "backupId": "0f6d3c2a-8b1e-4c5d-9a7f-112233445566",
              "worldId": "7a1b2c3d-4e5f-4a6b-8c7d-8e9fa0b1c2d3",
              "worldName": "Golden Wörld 世界",
              "label": "Before the <dragon> & \\"end\\"",
              "createdAt": "2026-09-01T12:34:56.789Z",
              "trigger": "MANUAL",
              "sourceFileCount": 3,
              "sourceByteCount": 266240,
              "changedFileCount": 2,
              "contentSha256": "3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f3f",
              "inventorySha256": "a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0",
              "gameVersion": {
                "name": "26.3",
                "dataVersion": 4556
              },
              "sourceIdentity": "c1f161dcc2c7ee8e0970731fe99169335e5b3a1beac65bc7a93909f8907b4005",
              "lfsPatterns": [
                "*.mca",
                "*.dat"
              ]
            }
            """;

    private static final String PLAIN_SNAPSHOT_JSON = """
            {
              "storageFormatVersion": 1,
              "formatVersion": 1,
              "backupId": "1e2d3c4b-5a69-4788-97a6-b5c4d3e2f100",
              "worldId": "7a1b2c3d-4e5f-4a6b-8c7d-8e9fa0b1c2d3",
              "worldName": "Plain",
              "createdAt": "2026-09-01T12:00:00Z",
              "trigger": "WORLD_EXIT",
              "sourceFileCount": 0,
              "sourceByteCount": 0,
              "changedFileCount": 0,
              "contentSha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
              "inventorySha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
              "sourceIdentity": "46834a3e593e735a57267595d8e4988ac53e6fad4195ebe0b8f93b66ae92575a",
              "lfsPatterns": [
                "*.mca"
              ]
            }
            """;

    // The golden identities also pin the canonical text they hash, with and without a game version.
    @Test
    void manifestsKeepTheExactBytesStoredSnapshotsHoldAndReadThemBack() throws IOException {
        GitSnapshotManifest labeled =
                GitSnapshotManifest.create(GoldenFixtures.labeledManifest(), List.of("*.mca", "*.dat"));
        GitSnapshotManifest plain = GitSnapshotManifest.create(GoldenFixtures.plainManifest(), List.of("*.mca"));

        assertEquals(LABELED_SNAPSHOT_JSON, new String(GitSnapshotManifestCodec.encode(labeled), StandardCharsets.UTF_8));
        assertEquals(PLAIN_SNAPSHOT_JSON, new String(GitSnapshotManifestCodec.encode(plain), StandardCharsets.UTF_8));
        assertEquals(labeled, GitSnapshotManifestCodec.decode(LABELED_SNAPSHOT_JSON.getBytes(StandardCharsets.UTF_8)));
        assertEquals(plain, GitSnapshotManifestCodec.decode(PLAIN_SNAPSHOT_JSON.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void rejectsVersionsItDoesNotKnow() {
        for (String json : List.of(
                PLAIN_SNAPSHOT_JSON.replace("\"storageFormatVersion\": 1", "\"storageFormatVersion\": 3"),
                PLAIN_SNAPSHOT_JSON.replace("\"formatVersion\": 1",
                        "\"formatVersion\": " + (BackupManifest.CURRENT_FORMAT_VERSION + 1)))) {
            assertThrows(IOException.class,
                    () -> GitSnapshotManifestCodec.decode(json.getBytes(StandardCharsets.UTF_8)));
        }
    }

    @Test
    void remoteBranchNamesNeverChangeBecauseRemoteBackupsDependOnThem() {
        assertEquals("refs/heads/backups/2026-07-21/22-33-23Z-859d850e-c1ad-4e42-b649-16c64aeaa846",
                GitRemote.branchName(BackupId.parse("859d850e-c1ad-4e42-b649-16c64aeaa846"),
                        Instant.parse("2026-07-21T22:33:23Z")));
    }
}
