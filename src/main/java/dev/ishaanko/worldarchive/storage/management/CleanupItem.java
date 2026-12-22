package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.model.BackupId;
import java.time.Instant;
import java.util.Optional;

public record CleanupItem(
        BackupId backupId,
        Instant createdAt,
        Optional<String> label,
        long changedFileCount,
        Optional<String> gitRef,
        Optional<String> zipArtifactId,
        long estimatedGitBytes,
        long exactZipBytes,
        boolean removesRestorePoint) {
    public boolean removeGit() {
        return gitRef.isPresent();
    }

    public boolean removeZip() {
        return zipArtifactId.isPresent();
    }

    public long estimatedReclaimableBytes() {
        return Math.addExact(estimatedGitBytes, exactZipBytes);
    }
}
