package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.WorldId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/** Backup operations on the catalog. Stages never depend on the render or server thread to finish. */
public interface BackupService {
    CompletionStage<List<BackupRecord>> listBackups(Optional<WorldId> worldId);

    CompletionStage<RestoreBackupResult> restoreBackup(
            RestoreBackupRequest request, ProgressListener progressListener);

    /**
     * Results arrive in request order; a backup that could not be deleted, or that changed since it was
     * confirmed, is reported as failed instead of failing the others.
     */
    CompletionStage<List<BackupResult>> deleteBackups(
            List<DeleteBackupRequest> requests, ProgressListener progressListener);

    CompletionStage<BackupResult> verifyBackup(BackupId backupId, ProgressListener progressListener);

    CompletionStage<BackupResult> syncBackup(BackupId backupId, ProgressListener progressListener);

    /** Syncs in the order given; one failure does not stop the rest, and a cancel keeps what was synced. */
    CompletionStage<List<BackupResult>> syncBackups(
            WorldId worldId, List<BackupId> backupIds, ProgressListener progressListener);
}
