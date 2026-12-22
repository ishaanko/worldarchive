package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.model.ArtifactOwnership;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.storage.git.GitSnapshot;
import dev.ishaanko.worldarchive.storage.zip.ZipArchiveSize;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStore;
import java.util.List;
import java.util.Map;
import java.util.Optional;

record Snapshot(
        WorldConfig world,
        List<BackupRecord> records,
        ZipBackupStore zipStore,
        Map<BackupId, ZipArchiveSize> zipArchives,
        Map<BackupId, GitSnapshot> localGitSnapshots,
        long gitBytes,
        long zipBytes,
        boolean unmeteredStoragePresent,
        String fingerprint) {
    long totalBytes() {
        return Math.addExact(gitBytes, zipBytes);
    }

    Optional<BackupRecord> record(BackupId backupId) {
        return records.stream().filter(record -> record.manifest().backupId().equals(backupId)).findFirst();
    }

    Optional<String> zipArtifactId(BackupId backupId) {
        return Optional.ofNullable(zipArchives.get(backupId))
                .map(archive -> world.worldId() + "/" + archive.archivePath().getFileName());
    }

    static Optional<DestinationResult> destination(BackupRecord record, DestinationType type) {
        return record.result().destinations().stream()
                .filter(result -> result.destination() == type)
                .findFirst();
    }

    static boolean listsOwnZip(BackupRecord record) {
        return destination(record, DestinationType.ZIP)
                .filter(result -> result.ownership() != ArtifactOwnership.EXTERNAL && result.isDurable())
                .isPresent();
    }

    static boolean ownGitSnapshot(BackupRecord record) {
        return destination(record, DestinationType.GIT)
                .filter(result -> result.ownership() == ArtifactOwnership.MANAGED && result.isDurable())
                .isPresent();
    }

    static boolean synchronizedRemoteCopy(BackupRecord record) {
        return ownGitSnapshot(record) && destination(record, DestinationType.GIT)
                .filter(result -> result.syncStatus() == SyncStatus.SYNCED)
                .isPresent();
    }
}
