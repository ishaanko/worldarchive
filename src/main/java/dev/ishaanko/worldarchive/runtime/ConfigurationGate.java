package dev.ishaanko.worldarchive.runtime;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** The render and server threads call this gate, so it refuses instead of waiting. */
public final class ConfigurationGate {
    private final Runnable idle;
    private int work;
    private boolean folderChange;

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
