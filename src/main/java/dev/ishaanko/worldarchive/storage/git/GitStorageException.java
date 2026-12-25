package dev.ishaanko.worldarchive.storage.git;

public class GitStorageException extends Exception {
    public GitStorageException(String message) {
        super(message);
    }

    public GitStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
