package dev.ishaanko.worldarchive.model;

public enum SyncStatus {
    NOT_CONFIGURED,
    /** A complete local copy that the upload setting kept on this computer; Sync uploads it. */
    NOT_SYNCED,
    PENDING,
    SYNCED,
    FAILED
}
