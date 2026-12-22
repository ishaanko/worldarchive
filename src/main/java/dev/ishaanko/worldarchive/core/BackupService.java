package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.WorldId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

public interface BackupService {
    CompletionStage<List<BackupRecord>> listBackups(Optional<WorldId> worldId);

    CompletionStage<RestoreBackupResult> restoreBackup(
            RestoreBackupRequest request, ProgressListener progressListener);

    CompletionStage<List<BackupResult>> deleteBackups(
            List<DeleteBackupRequest> requests, ProgressListener progressListener);

    CompletionStage<BackupResult> verifyBackup(BackupId backupId, ProgressListener progressListener);

    CompletionStage<BackupResult> syncBackup(BackupId backupId, ProgressListener progressListener);

    CompletionStage<List<BackupResult>> syncBackups(
            WorldId worldId, List<BackupId> backupIds, ProgressListener progressListener);
}
