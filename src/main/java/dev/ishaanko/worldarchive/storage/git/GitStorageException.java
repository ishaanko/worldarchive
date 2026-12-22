package dev.ishaanko.worldarchive.storage.git;

/** A failure whose message a player can act on. */
public final class GitStorageException extends Exception {
    public GitStorageException(String message) {
        super(message);
    }

    public GitStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
