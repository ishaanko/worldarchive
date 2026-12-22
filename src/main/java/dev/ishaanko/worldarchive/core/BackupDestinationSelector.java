package dev.ishaanko.worldarchive.core;

import java.util.List;

@FunctionalInterface
public interface BackupDestinationSelector {
    /** Each destination type appears at most once. */
    List<BackupBackend> select(CreateBackupRequest request);
}
