package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.SafeText;

public record GitDeletion(Outcome outcome, String message) {
    public enum Outcome {
        DELETED,
        /** The remote had the only copy; the Git folder had none. */
        DELETED_FROM_REMOTE,
        NOT_FOUND,
        /** No copy here and no remote to check: a synced backup may still have a remote copy. */
        REMOTE_NOT_CONFIGURED,
        FAILED
    }

    public boolean failed() {
        return outcome == Outcome.FAILED;
    }

    static GitDeletion deleted() {
        return new GitDeletion(Outcome.DELETED, "Deleted");
    }

    static GitDeletion deletedFromRemote() {
        return new GitDeletion(Outcome.DELETED_FROM_REMOTE, "Deleted from the remote; this computer had no copy");
    }

    static GitDeletion notFound() {
        return new GitDeletion(Outcome.NOT_FOUND, "Neither this computer nor the remote has this backup");
    }

    static GitDeletion remoteNotConfigured() {
        return new GitDeletion(Outcome.REMOTE_NOT_CONFIGURED,
                "This computer has no copy, and the world has no remote to check for one");
    }

    static GitDeletion failed(String message) {
        return new GitDeletion(Outcome.FAILED, SafeText.of(message, "The backup could not be deleted", 1_024));
    }
}
