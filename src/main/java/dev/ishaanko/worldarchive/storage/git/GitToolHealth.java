package dev.ishaanko.worldarchive.storage.git;

import java.util.Optional;

/** Git and Git LFS, checked independently: a tool that works has a version, one that does not a failure. */
public record GitToolHealth(
        Optional<String> gitVersion,
        Optional<String> lfsVersion,
        Optional<String> gitFailure,
        Optional<String> lfsFailure) {
    public boolean gitAvailable() {
        return gitVersion.isPresent();
    }

    public boolean lfsAvailable() {
        return lfsVersion.isPresent();
    }

    /**
     * A local backup does not need Git LFS, but sync, restore from a remote and import do, and one rule
     * for every Git backup is easier to understand than one that changes when a remote is added.
     */
    public boolean available() {
        return gitAvailable() && lfsAvailable();
    }

    public String summary() {
        if (!gitAvailable() && !lfsAvailable()) {
            return "Git and Git LFS are not installed. Install Git with Git LFS and restart the game.";
        }
        if (!gitAvailable()) {
            return "Git is not installed or could not be started. Install Git and make sure it is on PATH.";
        }
        if (!lfsAvailable()) {
            return "Git LFS is not installed. Install Git LFS and restart the game.";
        }
        return "Git and Git LFS are available";
    }
}
