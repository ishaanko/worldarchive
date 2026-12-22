package dev.ishaanko.worldarchive.recovery;

import java.io.IOException;
import java.nio.file.Path;

@FunctionalInterface
public interface RestoredWorldMetadataFinalizer {
    RestoredWorldMetadataFinalizer NO_OP = (worldDirectory, displayName) -> {
    };

    void finalizeDisplayName(Path worldDirectory, String displayName) throws IOException;
}
