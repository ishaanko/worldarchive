package dev.ishaanko.worldarchive.model;

@FunctionalInterface
public interface ProgressListener {
    ProgressListener NO_OP = _ -> {
    };

    void onProgress(OperationProgress progress);
}
