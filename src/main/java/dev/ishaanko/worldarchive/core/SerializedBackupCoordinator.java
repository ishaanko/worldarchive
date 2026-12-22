package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.DestinationResult;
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

/**
 * Runs backups: a private capture of the world, then every selected destination in parallel, then the catalog
 * record. One capture of a world runs at a time, and the backups of one world write in the order their captures
 * finished. Triggers are never merged. A cancel stops a backup until it records; copies already made are kept.
 */
public final class SerializedBackupCoordinator {
    private final BackupCatalog catalog;
    private final FileSystemBackupCaptureFactory captureFactory;
    private final FileWorldInventoryStore inventoryStore;
    private final BackupDestinationSelector destinationSelector;
    private final WorldOperationGate captureMutex;
    private final WorldOperationGate operationGate;
    private final ExecutorService executor;
    private final Clock clock;
    // Never removed, so every operation of a world finds the same lane.
    private final ConcurrentMap<WorldId, Lane> lanes = new ConcurrentHashMap<>();

    /**
     * Coordinators of old and new settings share both gates: {@code captureMutex} admits one capture per world,
     * and {@code operationGate} also keeps restore, delete and cleanup out while destinations write.
     */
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

    /** Backs up a world that no game runs. */
    public CompletableFuture<BackupResult> createBackup(CreateBackupRequest request, ProgressListener listener) {
        return createBackup(request, CaptureKind.CLOSED_WORLD, () -> { }, listener);
    }

    /**
     * Captures the world on a worker, then writes it. {@code captured} runs exactly once, when the backup no
     * longer reads the world, also when it failed or was cancelled.
     */
    public CompletableFuture<BackupResult> createBackup(
            CreateBackupRequest request,
            CaptureKind kind,
            Runnable captured,
            ProgressListener listener) {
        List<BackupBackend> backends;
        try {
            backends = destinationSelector.select(request);
        } catch (RuntimeException exception) {
            captured.run();
            return CompletableFuture.failedFuture(exception);
        }
        if (backends.isEmpty()) {
            captured.run();
            return CompletableFuture.completedFuture(
                    new BackupResult(BackupId.create(), request.worldId(), List.of(), clock.instant()));
        }
        Operation operation = new Operation(request, backends, listener);
        operation.lane.add();
        operation.attach(AsyncTasks.supplyInterruptible(executor, () -> capture(operation, kind)))
                .whenComplete((capture, failure) -> {
                    Observers.safely(captured);
                    if (failure == null) {
                        enqueue(operation, capture);
                    } else {
                        finish(operation, null, failure);
                    }
                });
        return operation.result;
    }

    /** True while a backup of the world captures, waits, writes, or records. */
    public boolean isBusy(WorldId worldId) {
        return lane(worldId).busy();
    }

    /**
     * Completes once the world is not busy. A cancelled backup's stage completes before its workers stopped, so
     * a caller that must not change destination folders under a backup waits for this instead.
     */
    public CompletionStage<Void> whenIdle(WorldId worldId) {
        return lane(worldId).whenIdle();
    }

    private Lane lane(WorldId worldId) {
        return lanes.computeIfAbsent(worldId, ignored -> new Lane());
    }

    private CapturedBackup capture(Operation operation, CaptureKind kind) throws IOException, InterruptedException {
        CreateBackupRequest request = operation.request;
        operation.report(OperationPhase.PREPARING, 0, 0, "Preparing private world capture");
        try (WorldOperationGate.Permit copying = captureFactory.markCopying(request.worldDirectory());
                WorldOperationGate.Permit turn = captureMutex.enter(request.worldId())) {
            Optional<WorldInventory> previous = Optional.empty();
            try {
                previous = inventoryStore.load(request.worldId());
            } catch (IOException exception) {
                // Without the last inventory, every file counts as changed.
                operation.report(OperationPhase.PREPARING, 0, 0,
                        "Change inventory is unavailable; capturing a full baseline");
            }
            return captureFactory.capture(request, kind, operation.backupId, clock.instant(), previous,
                    (completed, total) ->
                            operation.report(OperationPhase.READING, completed, total, "Capturing world files"));
        }
    }

    /** Writes now, or queues behind the writing backup of the same world. */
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

    /** Starts one worker per destination; each can be interrupted and still reports the copy it made. */
    private void writeDestinations(Operation operation, WorldOperationGate.Permit permit) {
        try {
            BackupCapture capture;
            synchronized (operation.lane) {
                operation.permit = permit;
                capture = operation.cancelRequested ? null : operation.capture.capture();
            }
            if (capture == null) {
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
            // A continuation must always release the permit and the lane.
            finish(operation, null, throwable);
        }
    }

    /**
     * Records on a fresh worker, never on the destination worker that finished last: a cancelled write can leave
     * that thread interrupted, and file locks fail on an interrupted thread, losing the record of a finished copy.
     */
    private void commitOnExecutor(Operation operation, List<CompletableFuture<DestinationResult>> outcomes) {
        try {
            executor.execute(() -> commit(operation, outcomes));
        } catch (RejectedExecutionException exception) {
            // The game is closing. Recording here beats losing a finished copy.
            commit(operation, outcomes);
        }
    }

    /** Records every destination that made a copy, even when the backup was cancelled meanwhile. */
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
            if (destinations.stream().anyMatch(DestinationResult::isDurable)) {
                record(operation, capture, result);
            }
            if (cancelled) {
                finish(operation, null, cancellation());
            } else {
                finish(operation, result, null);
            }
        } catch (Throwable throwable) {
            // A continuation must always release the permit and the lane.
            finish(operation, null, throwable);
        }
    }

    private void record(Operation operation, BackupCapture capture, BackupResult result) throws IOException {
        long bytes = capture.manifest().sourceByteCount();
        operation.report(OperationPhase.PUBLISHING, bytes, bytes, "Recording backup metadata");
        try {
            catalog.add(new BackupRecord(capture.manifest(), result));
        } catch (IOException exception) {
            throw new IOException("The backup was saved, but WorldArchive could not add it to its backup list ("
                    + exception.getMessage() + "). It appears in the list after the game restarts.", exception);
        }
        try {
            inventoryStore.save(operation.request.worldId(), capture.inventory());
        } catch (IOException exception) {
            // The backup is recorded; the next backup of this world counts every file as changed.
            operation.report(OperationPhase.PUBLISHING, bytes, bytes,
                    "Backup complete; change inventory could not be updated");
        }
    }

    /**
     * Ends the operation once: deletes its capture, releases its permit and its place in the lane, reports and
     * completes its stage, and starts the next backup of the world.
     */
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
        if (capture != null) {
            try {
                capture.close();
            } catch (IOException exception) {
                // A leftover copy does not fail a backup that succeeded; the next game start removes it.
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
            // A cancelled operation reports nothing, so this is a real failure.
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

    /** A cancel is accepted only while RUNNING. */
    private enum Stage {
        RUNNING,
        COMMITTING,
        DONE
    }

    /**
     * One world's unfinished operations. Its monitor also guards the mutable fields of every operation of the
     * world, so a cancel and a stage change never interleave.
     */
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

        /** Returns the future to complete, outside the lock, when this was the last operation. */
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

    /** One backup from its capture to its catalog record. */
    private final class Operation {
        private final OperationId operationId = OperationId.create();
        private final BackupId backupId = BackupId.create();
        private final CreateBackupRequest request;
        private final List<BackupBackend> backends;
        private final ProgressListener listener;
        private final Lane lane;
        private final CompletableFuture<BackupResult> result = new CompletableFuture<>() {
            /**
             * Refused once the backup records. The stage completes as cancelled before the work is stopped, so an
             * interrupted worker cannot complete it with its own failure first.
             */
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                synchronized (lane) {
                    if (stage != Stage.RUNNING) {
                        return false;
                    }
                    cancelRequested = true;
                }
                boolean cancelled = super.cancel(mayInterruptIfRunning);
                stopWork();
                return cancelled;
            }
        };
        // Written under the lane's lock.
        private final List<InterruptibleFuture<?>> tasks = new ArrayList<>();
        private Stage stage = Stage.RUNNING;
        private volatile boolean cancelRequested;
        private CapturedBackup capture;
        private WorldOperationGate.Permit permit;

        private Operation(CreateBackupRequest request, List<BackupBackend> backends, ProgressListener listener) {
            this.request = request;
            this.backends = backends;
            this.listener = listener;
            this.lane = lane(request.worldId());
        }

        /**
         * Interrupts the running work, which then ends the operation. A queued operation has no worker to do
         * that; it is ended on a worker, because deleting its capture must not run on the render thread.
         */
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

        /** Nothing is reported after a cancel, and a listener never affects the backup. */
        private void report(OperationPhase phase, long completed, long total, String message) {
            if (!cancelRequested) {
                Observers.safely(() -> listener.onProgress(new OperationProgress(operationId, request.worldId(),
                        Optional.of(backupId), BackupOperation.CREATE, phase, completed, total, message)));
            }
        }

        /**
         * Several destinations are combined into one stream, so the first to finish cannot make the backup look
         * complete. A single one passes its own phases on, except its end: recording still follows.
         */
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
