package dev.ishaanko.worldarchive.runtime;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps backup folders from moving while WorldArchive writes into them. Neither side waits, because the render and
 * server threads call it: a refusal is an exception whose message the player can act on.
 */
public final class ConfigurationGate {
    private final Runnable idle;

    private int work;

    private boolean folderChange;

    /** @param idle runs outside the lock each time the last work permit is released */
    public ConfigurationGate(Runnable idle) {
        this.idle = idle;
    }

    public synchronized Permit enterWork() {
        if (folderChange) {
            throw new IllegalStateException("WorldArchive settings are being saved. Try again in a moment.");
        }
        work++;
        return new Permit(this::leaveWork);
    }

    /** For work that a settings change itself starts, so it is granted while that change runs. */
    synchronized Permit enterSettingsWork() {
        work++;
        return new Permit(this::leaveWork);
    }

    public synchronized Permit enterFolderChange() {
        if (folderChange || work > 0) {
            throw new IllegalStateException("Backup folders cannot change while a backup, restore, delete or"
                    + " import is running. Try again when it has finished.");
        }
        folderChange = true;
        return new Permit(this::leaveFolderChange);
    }

    /** For shutdown; true when no work holds a permit. */
    public synchronized boolean awaitIdle(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (work > 0) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        return true;
    }

    private void leaveWork() {
        boolean nowIdle;
        synchronized (this) {
            work--;
            nowIdle = work == 0;
            notifyAll();
        }
        if (nowIdle) {
            idle.run();
        }
    }

    private synchronized void leaveFolderChange() {
        folderChange = false;
    }

    /** Closing releases the hold once, from any thread. */
    public static final class Permit implements AutoCloseable {
        private final AtomicBoolean closed = new AtomicBoolean();

        private final Runnable release;

        private Permit(Runnable release) {
            this.release = release;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                release.run();
            }
        }
    }
}
