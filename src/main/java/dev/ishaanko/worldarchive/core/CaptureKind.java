package dev.ishaanko.worldarchive.core;

/** Whether the game may still write the world while it is copied; it can, even with autosave paused. */
public enum CaptureKind {
    OPEN_WORLD, CLOSED_WORLD
}
