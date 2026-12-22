package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.support.Digests;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** The metadata in every snapshot tree; the source identity in the commit message binds the commit to it. */
record GitSnapshotManifest(
        int storageFormatVersion,
        BackupManifest manifest,
        List<String> lfsPatterns,
        String sourceIdentity) {
    // Persisted: a version 1 tree stores every file whole, version 2 also holds region files as buckets.
    static final int WHOLE_FILES_VERSION = 1;

    static final int REGION_BUCKETS_VERSION = 2;

    GitSnapshotManifest {
        if (storageFormatVersion != WHOLE_FILES_VERSION && storageFormatVersion != REGION_BUCKETS_VERSION) {
            throw new IllegalArgumentException("Unsupported Git snapshot metadata version");
        }
        lfsPatterns = GitDestinationConfig.validateLfsPatterns(lfsPatterns);
        if (!sourceIdentity.equals(computeSourceIdentity(manifest))) {
            throw new IllegalArgumentException("Git snapshot source identity is invalid");
        }
    }

    static GitSnapshotManifest create(BackupManifest manifest, List<String> lfsPatterns) {
        return create(WHOLE_FILES_VERSION, manifest, lfsPatterns);
    }

    static GitSnapshotManifest create(int storageFormatVersion, BackupManifest manifest, List<String> lfsPatterns) {
        return new GitSnapshotManifest(
                storageFormatVersion,
                manifest,
                lfsPatterns,
                computeSourceIdentity(manifest));
    }

    String commitMessage() {
        return "WorldArchive snapshot\n\n"
                + "world-id: " + manifest.worldId() + "\n"
                + "backup-id: " + manifest.backupId() + "\n"
                + "source-identity: " + sourceIdentity + "\n";
    }

    // Stored snapshots depend on this exact text.
    static String computeSourceIdentity(BackupManifest manifest) {
        String canonical = "worldarchive-source-v1\n"
                + manifest.formatVersion() + "\n"
                + manifest.backupId() + "\n"
                + manifest.worldId() + "\n"
                + manifest.worldName() + "\n"
                + manifest.label().map(value -> "present:" + value).orElse("absent") + "\n"
                + manifest.createdAt() + "\n"
                + manifest.trigger() + "\n"
                + manifest.sourceFileCount() + "\n"
                + manifest.sourceByteCount() + "\n"
                + manifest.changedFileCount() + "\n"
                + manifest.contentSha256() + "\n"
                + manifest.inventorySha256() + "\n"
                + manifest.gameVersion()
                        .map(stamp -> "gameVersion:" + stamp.name() + "\n" + stamp.dataVersion() + "\n")
                        .orElse("");
        return Digests.hex(Digests.sha256().digest(canonical.getBytes(StandardCharsets.UTF_8)));
    }
}
