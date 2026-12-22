package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.model.BackupManifest;
import java.nio.file.Path;

public record ZipImportCandidate(BackupManifest manifest, Path archivePath, String archiveSha256) {
}
