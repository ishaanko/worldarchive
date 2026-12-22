package dev.ishaanko.worldarchive.storage.git;

import java.io.IOException;
import java.io.InputStream;

/** The boundary around native Git processes. */
@FunctionalInterface
public interface GitCommandRunner {
    GitCommandResult run(GitCommand command) throws IOException, InterruptedException;

    /** Hands standard output to the reader while the command runs; the result then carries none. */
    default GitCommandResult stream(GitCommand command, OutputReader reader)
            throws IOException, InterruptedException, GitStorageException {
        throw new UnsupportedOperationException("This runner does not stream");
    }

    @FunctionalInterface
    interface OutputReader {
        void read(InputStream output) throws IOException, InterruptedException, GitStorageException;
    }
}
