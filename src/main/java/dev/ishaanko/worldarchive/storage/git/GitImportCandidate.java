package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupManifest;

public record GitImportCandidate(BackupManifest manifest, String sourceRef, String commitId) {
}
