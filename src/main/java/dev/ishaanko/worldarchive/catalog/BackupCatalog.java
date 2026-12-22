package dev.ishaanko.worldarchive.catalog;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.WorldId;
import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

/** The persistent list of backups. It never deletes a backup's files. */
public interface BackupCatalog {
    void add(BackupRecord record) throws IOException;

    Optional<BackupRecord> find(BackupId backupId) throws IOException;

    List<BackupRecord> listAll() throws IOException;

    List<BackupRecord> list(WorldId worldId) throws IOException;

    Map<BackupId, Optional<BackupRecord>> updateAll(Map<BackupId, UnaryOperator<Optional<BackupRecord>>> changes)
            throws IOException;

    boolean lostRecords();

    default Optional<BackupRecord> update(BackupId backupId, UnaryOperator<BackupRecord> update) throws IOException {
        return updateAll(Map.of(backupId, current -> current.map(update))).get(backupId);
    }

    default Map<BackupId, CatalogMergeResult> mergeAll(Collection<BackupRecord> discovered) throws IOException {
        Map<BackupId, CatalogMergeResult> results = new HashMap<>();
        Map<BackupId, UnaryOperator<Optional<BackupRecord>>> changes = new LinkedHashMap<>();
        for (BackupRecord record : discovered) {
            BackupId backupId = record.manifest().backupId();
            UnaryOperator<Optional<BackupRecord>> merge = current -> {
                CatalogMergeResult result = CatalogMergeResult.merge(current, record);
                results.put(backupId, result);
                return Optional.of(result.record());
            };
            if (changes.putIfAbsent(backupId, merge) != null) {
                throw new IllegalArgumentException("Backup " + backupId + " was discovered twice");
            }
        }
        if (!changes.isEmpty()) {
            updateAll(changes);
        }
        return results;
    }
}
