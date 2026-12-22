package dev.ishaanko.worldarchive.core;

import java.util.List;

@FunctionalInterface
public interface BackupDestinationSelector {
    List<BackupBackend> select(CreateBackupRequest request);
}
