package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.model.BackupManifest;
import java.nio.file.Path;

public record ZipBackupArtifact(BackupManifest manifest, Path archivePath) {
    /** How the catalog records the archive. */
    public String artifactId() {
        return manifest.worldId() + "/" + archivePath.getFileName();
    }
}
