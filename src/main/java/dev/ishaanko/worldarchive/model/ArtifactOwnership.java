package dev.ishaanko.worldarchive.model;

public enum ArtifactOwnership {
    MANAGED,
    IMPORTED_MANAGED,
    /** Only referenced: WorldArchive never changes or deletes it. */
    EXTERNAL
}
