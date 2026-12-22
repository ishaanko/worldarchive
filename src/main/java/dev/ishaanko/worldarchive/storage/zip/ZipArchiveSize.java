package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.model.BackupId;
import java.nio.file.Path;

/** @param bytes the archive with its checksum file */
public record ZipArchiveSize(BackupId backupId, Path archivePath, long bytes) {
}
