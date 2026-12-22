package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;

public interface BackupBackend {
    DestinationType destinationType();

    // An interrupt asks the write to stop; a durable copy already made is still returned, for example as PENDING_SYNC.
    DestinationResult createBackup(BackupCapture capture, ProgressListener progressListener)
            throws InterruptedException;
}
