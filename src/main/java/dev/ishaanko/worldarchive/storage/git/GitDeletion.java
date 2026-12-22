package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.SafeText;

public record GitDeletion(Outcome outcome, String message) {
    public enum Outcome {
        /** This computer's copy, the remote copy, or both were removed; none is left. */
        DELETED,
        /** Neither this computer nor the world's remote has the backup. */
        NOT_FOUND,
        /** No copy here and no remote to check: for a backup that was synced, a remote copy may still exist. */
        REMOTE_NOT_CONFIGURED,
        /** Nothing more was removed than the message says; the backup still exists somewhere. */
        FAILED
    }

    public boolean failed() {
        return outcome == Outcome.FAILED;
    }

    static GitDeletion deleted() {
        return new GitDeletion(Outcome.DELETED, "Deleted");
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
