package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.BackupManifest;
import java.nio.file.Path;

/** A private copy of a world. Destinations only read it, and may trust the hashes in its inventory. */
public record BackupCapture(Path worldDirectory, BackupManifest manifest, WorldInventory inventory) {
}
