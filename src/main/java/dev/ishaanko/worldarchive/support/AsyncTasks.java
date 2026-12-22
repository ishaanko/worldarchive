package dev.ishaanko.worldarchive.support;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

public final class AsyncTasks {
    private AsyncTasks() {
    }

    public static <T> CompletionStage<T> supply(Executor executor, Supplier<T> operation) {
        try {
            return CompletableFuture.supplyAsync(operation, executor);
        } catch (RejectedExecutionException exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    public static <T> CompletionStage<T> supplyChecked(Executor executor, CheckedSupplier<T> operation) {
        return supply(executor, () -> {
            try {
                return operation.get();
            } catch (RuntimeException exception) {
                throw exception;
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        });
    }

    public static CompletionStage<Void> run(Executor executor, Runnable operation) {
        return supply(executor, () -> {
            operation.run();
            return null;
        });
    }

    public static <T> InterruptibleFuture<T> supplyInterruptible(Executor executor, InterruptibleOperation<T> operation) {
        InterruptibleFuture<T> result = new InterruptibleFuture<>();
        try {
            executor.execute(() -> result.run(operation));
        } catch (RejectedExecutionException exception) {
            result.completeExceptionally(exception);
        }
        return result;
    }

    public static <T> T await(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw exception;
        } catch (ExecutionException exception) {
            switch (exception.getCause()) {
                case Exception checked -> throw checked;
                case Error error -> throw error;
                case Throwable other -> throw new CompletionException(other);
            }
        }
    }

    public static boolean isCancellation(Throwable failure) {
        return failure instanceof CancellationException
                || failure != null && failure.getCause() instanceof CancellationException;
    }

    @FunctionalInterface
    public interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    @FunctionalInterface
    public interface InterruptibleOperation<T> {
        T run() throws Exception;
    }

    /** Interrupting keeps the outcome, so a backend that already published a durable artifact still reports it. */
    public static final class InterruptibleFuture<T> extends CompletableFuture<T> {
        private final Object lock = new Object();
        private Thread worker;
        private boolean stopRequested;

        private InterruptibleFuture() {
        }

        public void stop(boolean mayInterruptIfRunning) {
            synchronized (lock) {
                stopRequested = true;
                if (worker != null && mayInterruptIfRunning) {
                    worker.interrupt();
                }
            }
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            boolean cancelled = super.cancel(mayInterruptIfRunning);
            if (cancelled) {
                stop(mayInterruptIfRunning);
            }
            return cancelled;
        }

        private void run(InterruptibleOperation<T> operation) {
            synchronized (lock) {
                if (stopRequested || isDone()) {
                    completeExceptionally(new CancellationException("Operation was stopped before it started"));
                    return;
                }
                worker = Thread.currentThread();
            }
            T value = null;
            Throwable failure = null;
            try {
                value = operation.run();
            } catch (Throwable throwable) {
                failure = throwable;
            }
            // Dependents such as a catalog write run on this thread; file locks fail on an interrupted one.
            synchronized (lock) {
                worker = null;
                Thread.interrupted();
            }
            if (failure == null) {
                complete(value);
            } else {
                completeExceptionally(failure);
            }
        }
    }
}
