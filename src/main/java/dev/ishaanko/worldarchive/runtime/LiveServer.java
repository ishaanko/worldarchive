package dev.ishaanko.worldarchive.runtime;

import java.nio.file.Path;

/** The integrated server as {@link LiveWorldBackups} sees it; equal instances stand for the same server. */
public interface LiveServer {
    Path worldDirectory();

    String levelName();

    /**
     * Runs {@code task} on the server thread between ticks. A stopped server may run it at once
     * on the calling thread instead; see {@link #isServerThread}.
     *
     * @throws java.util.concurrent.RejectedExecutionException when the server takes no more tasks
     */
    void execute(Runnable task);

    boolean isServerThread();

    /** Writes every loaded chunk and all player data now. This and autosave: server thread only. */
    void saveAll();

    boolean isAutoSave();

    void setAutoSave(boolean enabled);

    /** A paused game does not tick. */
    int tickCount();
}
