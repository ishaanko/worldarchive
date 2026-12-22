package dev.ishaanko.worldarchive.model;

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
