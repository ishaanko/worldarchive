package dev.ishaanko.worldarchive.recovery;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.core.DeleteBackupRequest;
import dev.ishaanko.worldarchive.core.WorldOperationGate;
import dev.ishaanko.worldarchive.model.ArtifactOwnership;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ImportSourceId;
import dev.ishaanko.worldarchive.model.OperationId;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class RecoveryDeleteOperation {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");

    private static final String GONE = "This backup is no longer in the backup list; it may have been deleted already.";

    private static final String CHANGED = "This backup changed after you confirmed the delete. Select Delete again.";

    private final BackupCatalog catalog;
    private final Map<DestinationType, RecoveryDestination> destinations;
    private final FileBackupDeletionRegistry deletions;
    private final WorldOperationGate operationGate;
    private final Clock clock;

    RecoveryDeleteOperation(
            BackupCatalog catalog,
            Map<DestinationType, RecoveryDestination> destinations,
            FileBackupDeletionRegistry deletions,
            WorldOperationGate operationGate,
            Clock clock) {
        this.catalog = catalog;
        this.destinations = destinations;
        this.deletions = deletions;
        this.operationGate = operationGate;
        this.clock = clock;
    }

    List<BackupResult> delete(List<DeleteBackupRequest> requests, ProgressListener listener, CancellableTask<?> task)
            throws Exception {
        task.checkpoint();
        if (requests.isEmpty()) {
            throw new BackupRecoveryException("Select at least one backup to delete");
        }
        if (requests.stream().map(DeleteBackupRequest::backupId).distinct().count() != requests.size()) {
            throw new BackupRecoveryException("The same backup was selected twice");
        }
        Map<WorldId, List<DeleteBackupRequest>> byWorld = requests.stream().collect(
                Collectors.groupingBy(DeleteBackupRequest::worldId, LinkedHashMap::new, Collectors.toList()));
        Progress progress = new Progress(listener, requests.size());
        Map<BackupId, BackupResult> results = new HashMap<>();
        for (Map.Entry<WorldId, List<DeleteBackupRequest>> world : byWorld.entrySet()) {
            try {
                results.putAll(deleteWorld(world.getKey(), world.getValue(), progress, task));
            } catch (IOException failure) {
                task.checkpoint();
                String reason = "Nothing of this backup was deleted, because WorldArchive could not read or save"
                        + " its backup list (" + SafeText.from(failure, "no details", 300) + "). Try again.";
                world.getValue().forEach(request -> results.put(request.backupId(), failed(request, reason)));
                progress.finished(world.getKey(), world.getValue().size());
            }
        }
        progress.report(byWorld.keySet().iterator().next(), OperationPhase.COMPLETE, "Finished deleting backups");
        return requests.stream().map(request -> results.get(request.backupId())).toList();
    }

    private Map<BackupId, BackupResult> deleteWorld(
            WorldId worldId,
            List<DeleteBackupRequest> confirmed,
            Progress progress,
            CancellableTask<?> task) throws Exception {
        try (WorldOperationGate.Permit _ = operationGate.enter(worldId)) {
            progress.report(worldId, OperationPhase.PREPARING, "Deleting " + confirmed.size() + " backups");
            Map<BackupId, BackupRecord> listed = new HashMap<>();
            catalog.list(worldId).forEach(record -> listed.put(record.manifest().backupId(), record));
            Map<BackupId, BackupResult> results = new LinkedHashMap<>();
            List<BackupRecord> matched = new ArrayList<>();
            for (DeleteBackupRequest request : confirmed) {
                BackupRecord record = listed.get(request.backupId());
                if (record == null) {
                    results.put(request.backupId(), failed(request, GONE));
                } else if (!confirmedCopies(request.copies())
                        .equals(confirmedCopies(record.result().destinations()))) {
                    results.put(request.backupId(), failed(request, CHANGED));
                } else {
                    matched.add(record);
                }
            }
            if (!matched.isEmpty()) {
                results.putAll(task.commitIfActive(() -> deleteMatched(worldId, matched, progress)));
            }
            progress.finished(worldId, confirmed.size());
            return results;
        }
    }

    // Marked deleted before any file changes. A backup that keeps a copy stays listed and is unmarked, and so is one of
    // which a folder had no copy: the mark would hide a copy whose folder is chosen again.
    private Map<BackupId, BackupResult> deleteMatched(WorldId worldId, List<BackupRecord> records, Progress progress)
            throws IOException {
        deletions.mark(records.stream().map(record -> record.manifest().backupId()).toList());
        Map<DestinationType, Map<BackupId, DestinationResult>> outcomes = new EnumMap<>(DestinationType.class);
        Set<BackupId> maybeElsewhere = new HashSet<>();
        for (RecoveryDestination destination : destinations.values()) {
            List<BackupRecord> holding = records.stream()
                    .filter(record -> RecoverySupport.copy(record, destination.type()).isPresent())
                    .toList();
            if (!holding.isEmpty()) {
                String label = RecoverySupport.label(destination.type());
                progress.report(worldId, OperationPhase.WRITING, "Deleting " + label + " copies");
                RecoveryDestination.Deletions deleted = destination.delete(worldId, holding);
                outcomes.put(destination.type(), deleted.results());
                maybeElsewhere.addAll(deleted.onlyOnRemote());
                deleted.results().forEach((backupId, result) -> {
                    if (result.status() == DestinationStatus.SKIPPED) {
                        maybeElsewhere.add(backupId);
                    }
                });
            }
        }
        maybeElsewhere.addAll(unlist(records, outcomes));
        try {
            deletions.unmark(maybeElsewhere);
        } catch (IOException failure) {
            LOGGER.warn("Backups that may still have a copy are still marked deleted, so a rebuild of the backup list"
                    + " will not list them again: {}", failure.toString());
        }
        Map<BackupId, BackupResult> results = new LinkedHashMap<>();
        for (BackupRecord record : records) {
            BackupId backupId = record.manifest().backupId();
            List<DestinationResult> attempts = RecoverySupport.copies(record).stream()
                    .map(copy -> outcomes.get(copy.destination()).get(backupId))
                    .toList();
            Instant now = clock.instant();
            Instant created = record.manifest().createdAt();
            results.put(backupId, new BackupResult(backupId, worldId, attempts, now.isBefore(created) ? created : now));
        }
        return results;
    }

    // When the catalog cannot be saved, every backup stays listed, so each deleted copy is reported as failed.
    private Set<BackupId> unlist(
            List<BackupRecord> records,
            Map<DestinationType, Map<BackupId, DestinationResult>> outcomes) {
        Map<BackupId, UnaryOperator<Optional<BackupRecord>>> changes = new LinkedHashMap<>();
        for (BackupRecord record : records) {
            changes.put(record.manifest().backupId(), current -> current
                    .map(existing -> withoutDeletedCopies(existing, outcomes))
                    .filter(existing -> existing.result().hasCopy()));
        }
        try {
            return catalog.updateAll(changes).entrySet().stream()
                    .filter(entry -> entry.getValue().isPresent())
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toSet());
        } catch (IOException failure) {
            String reason = "but the backup list could not be saved ("
                    + SafeText.from(failure, "it could not be written", 300)
                    + "), so the backup is still listed. Delete it again to update the list.";
            outcomes.replaceAll((type, deleted) -> deleted.entrySet().stream().collect(Collectors.toMap(
                    Map.Entry::getKey,
                    entry -> switch (entry.getValue().status()) {
                        case SUCCESS -> DestinationResult.failed(type, "Deleted, " + reason);
                        case SKIPPED -> DestinationResult.failed(type, "No copy was found to delete, " + reason);
                        default -> entry.getValue();
                    })));
            return changes.keySet();
        }
    }

    private static BackupRecord withoutDeletedCopies(
            BackupRecord record,
            Map<DestinationType, Map<BackupId, DestinationResult>> outcomes) {
        BackupId backupId = record.manifest().backupId();
        return record.withDestinations(record.result().destinations().stream()
                .filter(destination -> !Optional.ofNullable(outcomes.get(destination.destination()))
                        .map(deleted -> deleted.get(backupId))
                        .filter(outcome -> outcome.status() == DestinationStatus.SKIPPED
                                || outcome.status() == DestinationStatus.SUCCESS
                                        && outcome.artifactId().equals(destination.artifactId()))
                        .isPresent())
                .toList());
    }

    private BackupResult failed(DeleteBackupRequest request, String reason) {
        List<DestinationResult> failures = confirmedCopies(request.copies()).stream()
                .map(ConfirmedCopy::type)
                .distinct()
                .sorted()
                .map(type -> DestinationResult.failed(type, reason))
                .toList();
        return new BackupResult(request.backupId(), request.worldId(), failures, clock.instant());
    }

    private static Set<ConfirmedCopy> confirmedCopies(Collection<DestinationResult> destinations) {
        return destinations.stream()
                .filter(DestinationResult::isDurable)
                .map(result -> new ConfirmedCopy(result.destination(), result.artifactId().orElseThrow(),
                        result.ownership(), result.importSourceId(), result.syncStatus()))
                .collect(Collectors.toUnmodifiableSet());
    }

    // The prompt names a remote copy only for a synced backup, so a copy synced since is not the confirmed one.
    private record ConfirmedCopy(
            DestinationType type,
            String artifactId,
            ArtifactOwnership ownership,
            Optional<ImportSourceId> importSourceId,
            SyncStatus syncStatus) {
    }

    private static final class Progress {
        private final ProgressListener listener;
        private final OperationId operationId = OperationId.create();
        private final int total;
        private int finished;

        private Progress(ProgressListener listener, int total) {
            this.listener = listener;
            this.total = total;
        }

        private void report(WorldId worldId, OperationPhase phase, String message) {
            RecoverySupport.report(listener, operationId, worldId, Optional.empty(), BackupOperation.DELETE, phase,
                    finished, total, message);
        }

        private void finished(WorldId worldId, int backups) {
            finished += backups;
            report(worldId, OperationPhase.WRITING, "Deleted " + finished + " of " + total + " backups");
        }
    }
}
