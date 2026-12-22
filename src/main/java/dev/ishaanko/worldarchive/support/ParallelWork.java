package dev.ishaanko.worldarchive.support;

import java.io.IOException;
import java.util.Collection;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicReference;

/** Runs a task per item on virtual threads; never returns while a worker still runs, even when cancelled. */
public final class ParallelWork {
    /** For work that computes more than it waits: half the processors stay free for the game. */
    public static final int CPU_WORKERS = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);

    private ParallelWork() {
    }

    @FunctionalInterface
    public interface Task<T, E extends Exception> {
        void run(T item) throws IOException, InterruptedException, E;
    }

    /** The first failure stops the other workers and is thrown as it is. */
    public static <T, E extends Exception> void forEach(Collection<T> items, int parallelism, Task<T, E> task)
            throws IOException, InterruptedException, E {
        Iterator<T> remaining = items.iterator();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread[] workers = new Thread[Math.min(parallelism, items.size())];
        Runnable work = () -> {
            try {
                for (T item = next(remaining); item != null && failure.get() == null; item = next(remaining)) {
                    task.run(item);
                }
            } catch (Throwable throwable) {
                if (failure.compareAndSet(null, throwable)) {
                    interruptAll(workers);
                }
            }
        };
        for (int index = 0; index < workers.length; index++) {
            workers[index] = Thread.ofVirtual().name("worldarchive-worker-" + index).unstarted(work);
        }
        for (Thread worker : workers) {
            worker.start();
        }
        joinAll(workers);
        ParallelWork.<E>rethrow(failure.get());
    }

    private static <T> T next(Iterator<T> items) {
        synchronized (items) {
            return items.hasNext() ? items.next() : null;
        }
    }

    private static void interruptAll(Thread[] workers) {
        for (Thread worker : workers) {
            worker.interrupt();
        }
    }

    private static void joinAll(Thread[] workers) throws InterruptedException {
        InterruptedException interrupted = null;
        for (Thread worker : workers) {
            while (worker.isAlive()) {
                try {
                    worker.join();
                } catch (InterruptedException exception) {
                    interrupted = exception;
                    interruptAll(workers);
                }
            }
        }
        if (interrupted != null) {
            throw interrupted;
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Exception> void rethrow(Throwable failure) throws IOException, InterruptedException, E {
        switch (failure) {
            case null -> { }
            case IOException exception -> throw exception;
            case InterruptedException exception -> throw exception;
            case RuntimeException exception -> throw exception;
            case Error error -> throw error;
            default -> throw (E) failure;
        }
    }
}
