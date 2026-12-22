package dev.ishaanko.worldarchive.ui.model;

import java.time.Instant;
import java.util.Optional;

/** One world in the World Backups list; {@code recoveryOnly} when its folder is gone. */
public record BackupWorldEntry(
        BackupWorldContext context, boolean recoveryOnly, int backupCount, Optional<Instant> lastBackupAt) {
}
