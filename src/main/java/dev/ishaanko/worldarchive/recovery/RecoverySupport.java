package dev.ishaanko.worldarchive.recovery;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.core.WorldOperationGate;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationId;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import dev.ishaanko.worldarchive.support.Observers;
import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

final class RecoverySupport {
    private RecoverySupport() {
    }

    @FunctionalInterface
    interface RecordOperation<R> {
        R run(BackupRecord record) throws Exception;
    }

    static BackupRecord requireRecord(BackupCatalog catalog, BackupId backupId) throws IOException {
        return catalog.find(backupId).orElseThrow(() -> new BackupRecoveryException(
                "This backup is no longer in the backup list. Open the list again."));
    }

    static <R> R inWorldOf(
            BackupCatalog catalog,
            WorldOperationGate gate,
            BackupId backupId,
            CancellableTask<?> task,
            RecordOperation<R> operation) throws Exception {
        task.checkpoint();
        BackupRecord record = requireRecord(catalog, backupId);
        try (WorldOperationGate.Permit _ = gate.enter(record.manifest().worldId())) {
            task.checkpoint();
            BackupRecord current = requireRecord(catalog, backupId);
            if (!record.manifest().equals(current.manifest())) {
                throw new BackupRecoveryException("The backup changed while the operation waited. Try again.");
            }
            return operation.run(current);
        }
    }

    static List<DestinationResult> copies(BackupRecord record) {
        return record.result().destinations().stream()
                .filter(DestinationResult::isDurable)
                .sorted(Comparator.comparing(DestinationResult::destination))
                .toList();
    }

    static Optional<DestinationResult> copy(BackupRecord record, DestinationType type) {
        return copies(record).stream().filter(copy -> copy.destination() == type).findFirst();
    }

    static BackupRecord withDestinations(BackupRecord record, List<DestinationResult> destinations) {
        return new BackupRecord(record.manifest(), new BackupResult(record.manifest().backupId(),
                record.manifest().worldId(), destinations, record.result().completedAt()));
    }

    // Waits out an interrupt after asking the operation to stop, so nothing it writes outlives the wait.
    static <T> T awaitStopped(CompletionStage<T> stage) throws Exception {
        CompletableFuture<T> future = stage.toCompletableFuture();
        try {
            return AsyncTasks.await(future);
        } catch (InterruptedException interrupted) {
            if (future instanceof AsyncTasks.InterruptibleFuture<T> running) {
                running.stop(true);
            }
            try {
                return future.join();
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof Exception cause) {
                    throw cause;
                }
                throw failure;
            } finally {
                Thread.currentThread().interrupt();
            }
        }
    }

    static String label(DestinationType type) {
        return type == DestinationType.ZIP ? "ZIP" : "Git";
    }

    static void report(
            ProgressListener listener,
            OperationId operationId,
            WorldId worldId,
            Optional<BackupId> backupId,
            BackupOperation operation,
            OperationPhase phase,
            long completed,
            long total,
            String message) {
        OperationProgress progress = new OperationProgress(
                operationId, worldId, backupId, operation, phase, completed, total, message);
        Observers.safely(() -> listener.onProgress(progress));
    }
}
