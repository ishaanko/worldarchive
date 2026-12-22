package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.core.BackupBackend;
import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationId;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.support.Observers;
import java.io.IOException;
import java.util.Optional;

public final class ZipBackupBackend implements BackupBackend {
    private final ZipBackupStoreResolver stores;

    public ZipBackupBackend(ZipBackupStoreResolver stores) {
        this.stores = stores;
    }

    @Override
    public DestinationType destinationType() {
        return DestinationType.ZIP;
    }

    @Override
    public DestinationResult createBackup(BackupCapture capture, ProgressListener listener) throws InterruptedException {
        Progress progress = new Progress(capture.manifest(), listener);
        progress.report(OperationPhase.PREPARING, 0, "Preparing ZIP backup");
        try {
            ZipBackupArtifact artifact = stores.store(capture.manifest().worldId()).create(capture, progress::writing);
            progress.report(OperationPhase.COMPLETE, progress.total, "ZIP backup complete");
            return DestinationResult.success(DestinationType.ZIP, artifact.artifactId())
                    .withVerification(VerificationStatus.VERIFIED);
        } catch (IOException exception) {
            if (Thread.interrupted()) {
                InterruptedException cancelled = new InterruptedException("The ZIP backup was cancelled");
                cancelled.initCause(exception);
                throw cancelled;
            }
            progress.report(OperationPhase.FAILED, 0, "ZIP backup failed");
            return DestinationResult.failed(DestinationType.ZIP, exception instanceof ZipBackupException
                    ? exception.getMessage()
                    : "The ZIP backup could not be written (" + ZipBackupException.reason(exception) + ").");
        }
    }

    private static final class Progress {
        private final BackupManifest manifest;
        private final ProgressListener listener;
        private final OperationId operationId = OperationId.create();
        private final long total;
        private long reportedPercent = -1;

        Progress(BackupManifest manifest, ProgressListener listener) {
            this.manifest = manifest;
            this.listener = listener;
            this.total = manifest.sourceByteCount();
        }

        void writing(long completed) {
            long percent = total == 0 ? 100 : completed * 100 / total;
            if (percent != reportedPercent) {
                reportedPercent = percent;
                report(OperationPhase.WRITING, completed, "Writing ZIP backup");
            }
        }

        void report(OperationPhase phase, long completed, String message) {
            OperationProgress progress = new OperationProgress(operationId, manifest.worldId(),
                    Optional.of(manifest.backupId()), BackupOperation.CREATE, phase, completed, total, message);
            Observers.safely(() -> listener.onProgress(progress));
        }
    }
}
