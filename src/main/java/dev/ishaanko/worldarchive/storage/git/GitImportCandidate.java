package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupManifest;

/** A snapshot commit found by an import preview and pinned in its private repository. */
public record GitImportCandidate(BackupManifest manifest, String sourceRef, String commitId) {
}
