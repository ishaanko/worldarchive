package dev.ishaanko.worldarchive.storage.git;

import java.io.IOException;

@FunctionalInterface
interface GitInterruptibleOperation<T> {
    T run() throws IOException, InterruptedException, GitStorageException;
}
