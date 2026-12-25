package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.core.FileSystemBackupCaptureFactory.CopyMark;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationId;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SensitiveDataRedactor;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import dev.ishaanko.worldarchive.support.AsyncTasks.InterruptibleFuture;
import dev.ishaanko.worldarchive.support.Observers;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

public final class SerializedBackupCoordinator {
    private final BackupCatalog catalog;
    private final FileSystemBackupCaptureFactory captureFactory;
    private final FileWorldInventoryStore inventoryStore;
    private final BackupDestinationSelector destinationSelector;
    private final WorldOperationGate captureMutex;
    private final WorldOperationGate operationGate;
    private final ExecutorService executor;
    private final Clock clock;
    private final ConcurrentMap<WorldId, Lane> lanes = new ConcurrentHashMap<>();

    // Coordinators of old and new settings share both gates; operationGate also keeps restore, delete and cleanup out.
    public SerializedBackupCoordinator(
            BackupCatalog catalog,
            FileSystemBackupCaptureFactory captureFactory,
            FileWorldInventoryStore inventoryStore,
            BackupDestinationSelector destinationSelector,
            WorldOperationGate captureMutex,
            WorldOperationGate operationGate,
            ExecutorService executor,
            Clock clock) {
        this.catalog = catalog;
        this.captureFactory = captureFactory;
        this.inventoryStore = inventoryStore;
        this.destinationSelector = destinationSelector;
        this.captureMutex = captureMutex;
        this.operationGate = operationGate;
        this.executor = executor;
        this.clock = clock;
    }

    public CompletableFuture<BackupResult> createBackup(CreateBackupRequest request, ProgressListener listener) {
        CopyMark mark = captureFactory.markCopying(request.worldDirectory());
        return createBackup(request, WorldSaver.CLOSED_WORLD, mark, () -> { }, listener);
    }

    // When the backup no longer reads the world, also when it failed or was cancelled, the mark is closed and captured
    // runs, once. A copy of a closed world fails if the world was opened after its mark was made.
    public CompletableFuture<BackupResult> createBackup(
            CreateBackupRequest request,
            WorldSaver saver,
            CopyMark mark,
            Runnable captured,
            ProgressListener listener) {
        List<BackupBackend> backends;
        try {
            backends = destinationSelector.select(request);
        } catch (RuntimeException exception) {
            mark.close();
            captured.run();
            return CompletableFuture.failedFuture(exception);
        }
        if (backends.isEmpty()) {
            mark.close();
            captured.run();
            return CompletableFuture.completedFuture(
                    new BackupResult(BackupId.create(), request.worldId(), List.of(), clock.instant()));
        }
        Operation operation = new Operation(request, BackupId.create(), backends, listener);
        operation.lane.add();
        operation.attach(AsyncTasks.supplyInterruptible(executor, () -> capture(operation, saver, mark)))
                .whenComplete((capture, failure) -> {
                    mark.close();
                    Observers.safely(captured);
                    if (failure == null) {
                        enqueue(operation, capture);
                    } else {
                        finish(operation, null, failure);
                    }
                });
        return operation.result;
    }

    /**
     * Finishes an exit backup of an earlier game from its private copy, never from the world. A try that makes no copy
     * leaves it for the next start while the record allows one.
     */
    public CompletableFuture<BackupResult> finishExitBackup(
            CreateBackupRequest request, ExitRecord exit, BackupCapture copy, ProgressListener listener) {
        Operation operation = new Operation(request, exit.backupId(), destinationSelector.select(request), listener);
        operation.capture = new CapturedBackup(copy, new CaptureWorkspace.Lease(copy.worldDirectory(), Optional.of(exit)));
        operation.finishing = true;
        operation.lane.add();
        operation.attach(AsyncTasks.supplyInterruptible(executor, () -> {
            captureFactory.requireIntact(copy, (completed, total) ->
                    operation.report(OperationPhase.VERIFYING, completed, total, "Checking the copy of the world"));
            return operation.capture;
        })).whenComplete((capture, failure) -> {
            if (failure == null) {
                enqueue(operation, capture);
            } else {
                finish(operation, null, failure);
            }
        });
        return operation.result;
    }

    public boolean isBusy(WorldId worldId) {
        return lane(worldId).busy();
    }

    /** A cancelled backup completes before its workers stopped; wait for this before changing destination folders. */
    public CompletionStage<Void> whenIdle(WorldId worldId) {
        return lane(worldId).whenIdle();
    }

    private Lane lane(WorldId worldId) {
        return lanes.computeIfAbsent(worldId, ignored -> new Lane());
    }

    private CapturedBackup capture(Operation operation, WorldSaver saver, CopyMark mark)
            throws IOException, InterruptedException {
        CreateBackupRequest request = operation.request;
        operation.report(OperationPhase.PREPARING, 0, 0, "Preparing to copy the world");
        try (WorldOperationGate.Permit turn = captureMutex.enter(request.worldId())) {
            Optional<WorldInventory> previous = Optional.empty();
            try {
                previous = inventoryStore.load(request.worldId());
            } catch (IOException exception) {
                operation.report(OperationPhase.PREPARING, 0, 0,
                        "The file list of the last backup is unreadable. Every file counts as changed.");
            }
            CapturedBackup captured = captureFactory.capture(
                    request, saver, mark, operation.backupId, clock.instant(), previous, (completed, total) ->
                            operation.report(OperationPhase.READING, completed, total, "Copying world files"));
            // In one step with a cancel, so a cancelled backup never has a complete record.
            synchronized (operation.lane) {
                operation.capture = captured;
                if (!operation.cancelRequested) {
                    captured.lease().exit().ifPresent(ExitRecord::complete);
                }
            }
            return captured;
        }
    }

    private void enqueue(Operation operation, CapturedBackup captured) {
        Lane lane = operation.lane;
        // Reported before queuing, so it never follows the writing report.
        if (lane.hasWriter()) {
            operation.report(OperationPhase.QUEUED, 0, 0, "Waiting for the previous backup of this world");
        }
        boolean cancelled;
        boolean writeNow = false;
        synchronized (lane) {
            operation.capture = captured;
            cancelled = operation.cancelRequested;
            if (!cancelled && lane.writer == null) {
                lane.writer = operation;
                writeNow = true;
            } else if (!cancelled) {
                lane.waiting.addLast(operation);
            }
        }
        if (cancelled) {
            finish(operation, null, cancellation());
        } else if (writeNow) {
            startWriting(operation);
        }
    }

    private void startWriting(Operation operation) {
        operation.attach(AsyncTasks.supplyInterruptible(
                        executor, () -> operationGate.enter(operation.request.worldId())))
                .whenComplete((permit, failure) -> {
                    if (failure == null) {
                        writeDestinations(operation, permit);
                    } else {
                        finish(operation, null, failure);
                    }
                });
    }

    private void writeDestinations(Operation operation, WorldOperationGate.Permit permit) {
        try {
            BackupCapture capture;
            synchronized (operation.lane) {
                operation.permit = permit;
                capture = operation.cancelRequested ? null : operation.capture.capture();
            }
            if (capture == null || operation.finishing && deletedByPlayer(operation.capture.lease().exit().get())) {
                finish(operation, null, cancellation());
                return;
            }
            long total = capture.manifest().sourceByteCount();
            operation.report(OperationPhase.WRITING, 0, total, DestinationProgressAggregator.WRITING_MESSAGE);
            DestinationProgressAggregator aggregator = new DestinationProgressAggregator(
                    operation.backends.stream().map(BackupBackend::destinationType).toList(), total);
            List<CompletableFuture<DestinationResult>> outcomes = new ArrayList<>();
            for (BackupBackend backend : operation.backends) {
                DestinationType destination = backend.destinationType();
                outcomes.add(operation.attach(AsyncTasks.supplyInterruptible(
                                executor,
                                () -> backend.createBackup(capture, progress ->
                                        operation.forward(aggregator, destination, progress))))
                        .handle((result, failure) -> destinationOutcome(destination, result, failure)));
            }
            CompletableFuture.allOf(outcomes.toArray(CompletableFuture[]::new))
                    .whenComplete((ignored, failure) -> commitOnExecutor(operation, outcomes));
        } catch (Throwable throwable) {
            finish(operation, null, throwable);
        }
    }

    // Record on a fresh worker: a cancelled write can leave its thread interrupted, and file locks fail on such a
    // thread, losing the record of a finished copy.
    private void commitOnExecutor(Operation operation, List<CompletableFuture<DestinationResult>> outcomes) {
        try {
            executor.execute(() -> commit(operation, outcomes));
        } catch (RejectedExecutionException exception) {
            commit(operation, outcomes);
        }
    }

    private void commit(Operation operation, List<CompletableFuture<DestinationResult>> outcomes) {
        try {
            boolean cancelled;
            BackupCapture capture;
            synchronized (operation.lane) {
                operation.stage = Stage.COMMITTING;
                cancelled = operation.cancelRequested;
                capture = operation.capture.capture();
            }
            BackupManifest manifest = capture.manifest();
            List<DestinationResult> destinations = outcomes.stream().map(CompletableFuture::join).toList();
            Instant now = clock.instant();
            Instant completedAt = now.isBefore(manifest.createdAt()) ? manifest.createdAt() : now;
            BackupResult result = new BackupResult(
                    manifest.backupId(), operation.request.worldId(), destinations, completedAt);
            if (result.hasCopy()) {
                record(operation, capture, result);
            }
            if (cancelled) {
                finish(operation, null, cancellation());
            } else {
                finish(operation, result, null);
            }
        } catch (Throwable throwable) {
            finish(operation, null, throwable);
        }
    }

    private void record(Operation operation, BackupCapture capture, BackupResult result) throws IOException {
        long bytes = capture.manifest().sourceByteCount();
        operation.report(OperationPhase.PUBLISHING, bytes, bytes, "Adding the backup to the list");
        try {
            catalog.add(new BackupRecord(capture.manifest(), result));
        } catch (IOException exception) {
            throw new BackupNotListedException(exception);
        }
        try {
            if (operation.finishing && hasNewerBackup(capture.manifest())) {
                return;
            }
            inventoryStore.save(operation.request.worldId(), capture.inventory());
        } catch (IOException exception) {
            operation.report(OperationPhase.PUBLISHING, bytes, bytes,
                    "The file list for the next backup could not be saved.");
        }
    }

    /** A damaged list proves nothing: the scan of the backup folders may not have found everything again. */
    public boolean deletedByPlayer(ExitRecord exit) throws IOException {
        return exit.wasListed() && !catalog.lostRecords() && catalog.find(exit.backupId()).isEmpty();
    }

    private boolean hasNewerBackup(BackupManifest manifest) throws IOException {
        return catalog.list(manifest.worldId()).stream()
                .anyMatch(other -> other.manifest().createdAt().isAfter(manifest.createdAt()));
    }

    /** Only a game that closes shuts the executor down, and then it cuts off what still runs. */
    private boolean leavesForNextStart(
            Operation operation, CapturedBackup capture, BackupResult result, Throwable failure) {
        Optional<ExitRecord> exit = capture.lease().exit().filter(ExitRecord::isComplete);
        if (exit.isEmpty() || operation.cancelRequested
                || failure instanceof CancellationException || failure instanceof DamagedCopyException) {
            return false;
        }
        if (executor.isShutdown()) {
            return result == null || result.destinations().stream()
                    .anyMatch(destination -> destination.status() == DestinationStatus.FAILED);
        }
        return operation.finishing && (result == null || !result.hasCopy()) && exit.get().mayTryAgain();
    }

    private void finish(Operation operation, BackupResult result, Throwable failure) {
        Lane lane = operation.lane;
        CapturedBackup capture;
        WorldOperationGate.Permit permit;
        Operation next = null;
        CompletableFuture<Void> idle;
        synchronized (lane) {
            if (operation.stage == Stage.DONE) {
                return;
            }
            operation.stage = Stage.DONE;
            capture = operation.capture;
            operation.capture = null;
            permit = operation.permit;
            operation.permit = null;
            idle = lane.remove();
            lane.waiting.remove(operation);
            if (lane.writer == operation) {
                next = lane.waiting.pollFirst();
                lane.writer = next;
            }
        }
        if (capture != null && !leavesForNextStart(operation, capture, result, failure)) {
            try {
                capture.close();
            } catch (IOException exception) {
                if (failure != null) {
                    failure.addSuppressed(exception);
                }
            }
        }
        if (permit != null) {
            permit.close();
        }
        if (failure == null) {
            operation.reportCompleted(result);
            operation.result.complete(result);
        } else {
            operation.report(OperationPhase.FAILED, 0, 0, "Backup could not be completed");
            operation.result.completeExceptionally(failure);
        }
        // Waiters learn that the world is idle only once its capture is deleted and its permit released.
        if (idle != null) {
            idle.complete(null);
        }
        if (next != null) {
            startWriting(next);
        }
    }

    private static DestinationResult destinationOutcome(
            DestinationType destination, DestinationResult result, Throwable failure) {
        if (failure instanceof CancellationException || failure instanceof InterruptedException) {
            return DestinationResult.failed(destination, "Cancelled before this destination finished");
        }
        if (failure != null || result == null || result.destination() != destination) {
            return DestinationResult.failed(
                    destination, "Destination failed before a trustworthy result was available");
        }
        return result;
    }

    private static CancellationException cancellation() {
        return new CancellationException("Backup was cancelled");
    }

    private enum Stage {
        RUNNING,
        COMMITTING,
        DONE
    }

    // A lane's monitor also guards the mutable fields of its world's operations, so cancel and stage never interleave.
    private static final class Lane {
        private final ArrayDeque<Operation> waiting = new ArrayDeque<>();
        private Operation writer;
        private int unfinished;
        private CompletableFuture<Void> idle = CompletableFuture.completedFuture(null);

        private synchronized void add() {
            if (unfinished++ == 0) {
                idle = new CompletableFuture<>();
            }
        }

        private synchronized CompletableFuture<Void> remove() {
            return --unfinished == 0 ? idle : null;
        }

        private synchronized CompletionStage<Void> whenIdle() {
            return idle.minimalCompletionStage();
        }

        private synchronized boolean busy() {
            return unfinished > 0;
        }

        private synchronized boolean hasWriter() {
            return writer != null;
        }
    }

    private final class Operation {
        private final OperationId operationId = OperationId.create();
        private final BackupId backupId;
        private final CreateBackupRequest request;
        private final List<BackupBackend> backends;
        private final ProgressListener listener;
        private final Lane lane;
        private final CompletableFuture<BackupResult> result = new CompletableFuture<>() {
            // Complete as cancelled before stopping the work, so an interrupted worker cannot complete it with its own
            // failure.
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                CapturedBackup cancelledCapture;
                synchronized (lane) {
                    if (stage != Stage.RUNNING) {
                        return false;
                    }
                    cancelRequested = true;
                    cancelledCapture = capture;
                }
                // At once, so a game that is killed right after the click does not finish the backup at its next start.
                if (cancelledCapture != null) {
                    cancelledCapture.lease().forget();
                }
                boolean cancelled = super.cancel(mayInterruptIfRunning);
                stopWork();
                return cancelled;
            }
        };
        private final List<InterruptibleFuture<?>> tasks = new ArrayList<>();
        private Stage stage = Stage.RUNNING;
        private volatile boolean cancelRequested;
        private CapturedBackup capture;
        private WorldOperationGate.Permit permit;
        private boolean finishing;

        private Operation(
                CreateBackupRequest request,
                BackupId backupId,
                List<BackupBackend> backends,
                ProgressListener listener) {
            this.request = request;
            this.backupId = backupId;
            this.backends = backends;
            this.listener = listener;
            this.lane = lane(request.worldId());
        }

        /** A queued operation has no worker to end it. Deleting its capture must not run on the render thread. */
        private void stopWork() {
            List<InterruptibleFuture<?>> running;
            boolean dequeued;
            synchronized (lane) {
                dequeued = lane.waiting.remove(this);
                running = List.copyOf(tasks);
            }
            running.forEach(task -> task.stop(true));
            if (dequeued) {
                try {
                    executor.execute(() -> finish(this, null, cancellation()));
                } catch (RejectedExecutionException exception) {
                    finish(this, null, cancellation());
                }
            }
        }

        private <T> InterruptibleFuture<T> attach(InterruptibleFuture<T> task) {
            boolean stop;
            synchronized (lane) {
                tasks.add(task);
                stop = cancelRequested;
            }
            if (stop) {
                task.stop(true);
            }
            return task;
        }

        private void report(OperationPhase phase, long completed, long total, String message) {
            if (!cancelRequested) {
                Observers.safely(() -> listener.onProgress(new OperationProgress(operationId, request.worldId(),
                        Optional.of(backupId), BackupOperation.CREATE, phase, completed, total, message)));
            }
        }

        private void forward(
                DestinationProgressAggregator aggregator, DestinationType destination, OperationProgress progress) {
            if (aggregator.aggregates()) {
                report(OperationPhase.WRITING, aggregator.accept(destination, progress), aggregator.totalUnits(),
                        DestinationProgressAggregator.WRITING_MESSAGE);
                return;
            }
            boolean done = progress.phase() == OperationPhase.COMPLETE || progress.phase() == OperationPhase.FAILED;
            report(done ? OperationPhase.WRITING : progress.phase(), progress.completedUnits(), progress.totalUnits(),
                    SensitiveDataRedactor.redact(progress.message()));
        }

        private void reportCompleted(BackupResult completed) {
            switch (completed.status()) {
                case SUCCESS -> report(OperationPhase.COMPLETE, 1, 1, "Backup complete");
                case PARTIAL_SUCCESS -> report(OperationPhase.COMPLETE, 1, 1, "Backup complete with warnings");
                case SKIPPED -> report(OperationPhase.COMPLETE, 1, 1, "Backup skipped");
                default -> report(OperationPhase.FAILED, 0, 0, "Backup destinations failed");
            }
        }
    }
}
