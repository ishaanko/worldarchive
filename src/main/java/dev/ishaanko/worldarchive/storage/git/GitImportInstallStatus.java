package dev.ishaanko.worldarchive.storage.git;

public enum GitImportInstallStatus {
    ADDED,
    /** The world already has this exact snapshot. */
    UNCHANGED,
    /** The world already has a different snapshot with the same backup ID. */
    CONFLICT,
    FAILED
}
