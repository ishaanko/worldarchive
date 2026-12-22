package dev.ishaanko.worldarchive.model;

public enum BackupOperation {
    CREATE,
    VERIFY,
    SYNC,
    DELETE,
    RESTORE,
    /** Rewrites a world's old Git backups in the bucket format. */
    CONVERT
}
