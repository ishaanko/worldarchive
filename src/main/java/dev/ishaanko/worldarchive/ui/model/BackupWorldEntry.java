package dev.ishaanko.worldarchive.ui.model;

import java.time.Instant;
import java.util.Optional;

public record BackupWorldEntry(
        BackupWorldContext context, boolean recoveryOnly, int backupCount, Optional<Instant> lastBackupAt) {
}
