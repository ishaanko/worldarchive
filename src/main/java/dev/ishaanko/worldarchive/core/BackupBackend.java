package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;

public interface BackupBackend {
    DestinationType destinationType();

    /**
     * Blocks until the copy is written; a destination problem is a result, not an exception. An interrupt asks it
     * to stop: a durable copy already made is still returned, for example as PENDING_SYNC when a push was cut short.
     */
    DestinationResult createBackup(BackupCapture capture, ProgressListener progressListener)
            throws InterruptedException;
}
