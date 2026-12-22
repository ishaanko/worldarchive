package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.support.FileSystemSafety;
import java.io.IOException;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GitTemporaryFiles {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");

    private GitTemporaryFiles() {
    }

    static void deleteTree(Path root) {
        try {
            FileSystemSafety.deleteTree(root);
        } catch (IOException exception) {
            LOGGER.warn("WorldArchive could not remove temporary files in {}: {}", root, exception.toString());
        }
    }
}
