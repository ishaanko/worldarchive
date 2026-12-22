package dev.ishaanko.worldarchive.model;

@FunctionalInterface
public interface CaptureProgressListener {
    CaptureProgressListener NO_OP = (_, _) -> {
    };

    void onProgress(long completedBytes, long totalBytes);
}
