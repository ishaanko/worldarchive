package dev.ishaanko.worldarchive.core;

import java.io.IOException;
import java.util.Collection;

/** A capture whose private folder is deleted when it is closed; closing it again does nothing. */
public record CapturedBackup(BackupCapture capture, Collection<String> folders, CaptureWorkspace.Lease lease)
        implements AutoCloseable {
    @Override
    public void close() throws IOException {
        lease.close();
    }
}
