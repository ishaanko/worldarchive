package dev.ishaanko.worldarchive.model;

/** Phases usually come in this order; a backup that waits for another one reports QUEUED after its capture. */
public enum OperationPhase {
    QUEUED,
    PREPARING,
    READING,
    WRITING,
    VERIFYING,
    PUBLISHING,
    COMPLETE,
    FAILED
}
