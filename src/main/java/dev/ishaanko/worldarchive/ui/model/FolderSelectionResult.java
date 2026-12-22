package dev.ishaanko.worldarchive.ui.model;

import java.nio.file.Path;

public sealed interface FolderSelectionResult {
    record Selected(Path path) implements FolderSelectionResult {
        public Selected {
            path = path.toAbsolutePath().normalize();
        }
    }

    record Cancelled() implements FolderSelectionResult {
    }

    record Failed(String message) implements FolderSelectionResult {
    }
}
