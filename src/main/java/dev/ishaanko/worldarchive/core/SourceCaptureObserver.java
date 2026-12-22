package dev.ishaanko.worldarchive.core;

import java.io.IOException;
import java.nio.file.Path;

/** Lets tests change or block a world while it is copied; several copy workers call it at once. */
public interface SourceCaptureObserver {
    SourceCaptureObserver NONE = new SourceCaptureObserver() {
    };

    default void beforeFileCopy(Path relativePath) throws IOException, InterruptedException {
    }

    default void afterFileCopy(Path relativePath) throws IOException, InterruptedException {
    }
}
