package dev.ishaanko.worldarchive.runtime;

import java.nio.file.Path;

public interface LiveServer {
    Path worldDirectory();

    String levelName();

    /** A stopped server may run the task at once on the calling thread; check isServerThread. */
    void execute(Runnable task);

    boolean isServerThread();

    /** saveAll and autosave: server thread only. */
    void saveAll();

    boolean isAutoSave();

    void setAutoSave(boolean enabled);

    int tickCount();
}
