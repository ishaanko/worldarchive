package dev.ishaanko.worldarchive.core;

import java.io.IOException;

/** A capture whose private folder is deleted when it is closed; closing it again does nothing. */
public record CapturedBackup(BackupCapture capture, CaptureWorkspace.Lease lease) implements AutoCloseable {
    @Override
    public void close() throws IOException {
        lease.close();
    }
}
