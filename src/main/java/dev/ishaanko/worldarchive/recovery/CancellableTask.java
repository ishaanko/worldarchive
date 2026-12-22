package dev.ishaanko.worldarchive.recovery;

import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

// Cancel does not complete this future; the worker stopping does, so dependents never run while it still writes.
// A commit, a storage change that must finish so the catalog matches the files, is never interrupted.
final class CancellableTask<T> extends CompletableFuture<T> implements Runnable {
    private final Operation<T> operation;

    // Guarded by this.
    private State state = State.WAITING;
    private Thread worker;
    private boolean cancelRequested;
    private boolean interruptWanted;
    private int commitDepth;

    CancellableTask(Operation<T> operation) {
        this.operation = operation;
    }

    @FunctionalInterface
    interface Operation<T> {
        T run(CancellableTask<T> task) throws Exception;
    }

    private enum State {
        WAITING,
        CANCELLED_BEFORE_START,
        RUNNING,
        PAST_POINT_OF_NO_RETURN,
        FINISHED
    }

    @Override
    public void run() {
        synchronized (this) {
            if (state != State.WAITING) {
                return;
            }
            state = State.RUNNING;
            worker = Thread.currentThread();
        }
        T value = null;
        Throwable failure = null;
        try {
            checkpoint();
            value = operation.run(this);
        } catch (Throwable throwable) {
            failure = throwable;
        }
        boolean cancelled;
        synchronized (this) {
            state = State.FINISHED;
            worker = null;
            cancelled = cancelRequested;
            if (cancelled && interruptWanted) {
                // This task's own interrupt; the next task on this thread must not see it.
                Thread.interrupted();
            }
        }
        if (failure == null) {
            complete(value);
        } else if (cancelled) {
            CancellationException cancellation = new CancellationException("The operation was cancelled");
            cancellation.initCause(failure);
            completeExceptionally(cancellation);
        } else {
            completeExceptionally(failure);
        }
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        synchronized (this) {
            if (state == State.RUNNING) {
                cancelRequested = true;
                interruptWanted |= mayInterruptIfRunning;
                if (mayInterruptIfRunning && commitDepth == 0) {
                    worker.interrupt();
                }
                return true;
            }
            if (state != State.WAITING) {
                return false;
            }
            state = State.CANCELLED_BEFORE_START;
        }
        return super.cancel(false);
    }

    synchronized void checkpoint() throws InterruptedException {
        if (cancelRequested || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("The operation was cancelled");
        }
    }

    <R> R commitIfActive(Callable<R> commit) throws Exception {
        synchronized (this) {
            checkpoint();
            commitDepth++;
        }
        return runCommit(commit);
    }

    <R> R mandatoryCommit(Callable<R> commit) throws Exception {
        synchronized (this) {
            commitDepth++;
        }
        return runCommit(commit);
    }

    <R> R pointOfNoReturn(Callable<R> publication) throws Exception {
        synchronized (this) {
            checkpoint();
            state = State.PAST_POINT_OF_NO_RETURN;
        }
        return publication.call();
    }

    private <R> R runCommit(Callable<R> commit) throws Exception {
        boolean interruptedBefore = Thread.interrupted();
        try {
            return commit.call();
        } finally {
            boolean deliver;
            synchronized (this) {
                commitDepth--;
                deliver = interruptedBefore || commitDepth == 0 && cancelRequested && interruptWanted;
            }
            if (deliver) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
