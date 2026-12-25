package dev.ishaanko.worldarchive.storage.git;

/** A Git LFS object on this computer is missing or does not hold the bytes that its name promises. */
final class GitDamagedObjectException extends GitStorageException {
    GitDamagedObjectException(GitLfsPointer pointer) {
        super("A Git LFS object of this backup is missing or damaged: " + pointer.sha256());
    }
}
