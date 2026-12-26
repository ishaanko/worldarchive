package dev.ishaanko.worldarchive.recovery;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.core.WorldOperationGate;
import dev.ishaanko.worldarchive.model.ArtifactOwnership;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationId;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitConversion;
import dev.ishaanko.worldarchive.storage.git.GitGroupSync;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class RecoveryHealthOperations {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    /** A group holds the world's lock in one stretch, and a cancel marks none of the group as synced. */
    private static final int SYNC_GROUP = 10;

    private final BackupCatalog catalog;
    private final Map<DestinationType, RecoveryDestination> destinations;
    private final GitRecoveryDestination git;
    private final WorldOperationGate operationGate;
    private final Clock clock;

    RecoveryHealthOperations(
            BackupCatalog catalog,
            Map<DestinationType, RecoveryDestination> destinations,
            GitRecoveryDestination git,
            WorldOperationGate operationGate,
            Clock clock) {
        this.catalog = catalog;
        this.destinations = destinations;
        this.git = git;
        this.operationGate = operationGate;
        this.clock = clock;
    }

    BackupResult verify(BackupId backupId, ProgressListener listener, CancellableTask<?> task) throws Exception {
        return RecoverySupport.inWorldOf(catalog, operationGate, backupId, task, current -> {
            OperationId operationId = OperationId.create();
            List<DestinationResult> copies = RecoverySupport.copies(current);
            report(listener, operationId, current, BackupOperation.VERIFY, OperationPhase.PREPARING, 0,
                    copies.size(), "Preparing backup verification");
            Map<DestinationType, RecoveryDestination.Outcome> outcomes = new EnumMap<>(DestinationType.class);
            for (DestinationResult copy : copies) {
                task.checkpoint();
                outcomes.put(copy.destination(), check(current, copy));
                report(listener, operationId, current, BackupOperation.VERIFY, OperationPhase.VERIFYING,
                        outcomes.size(), copies.size(), "Verifying destination artifacts");
            }
            task.checkpoint();
            BackupRecord updated = task.commitIfActive(() -> update(backupId, existing ->
                    existing.isDurable() && outcomes.containsKey(existing.destination())
                            ? existing.withVerification(outcomes.get(existing.destination()).status())
                            : existing));
            report(listener, operationId, updated, BackupOperation.VERIFY, OperationPhase.COMPLETE, copies.size(),
                    copies.size(), "Backup verification complete");
            return updated.withDestinations(updated.result().destinations().stream()
                    .map(copy -> withWarning(copy, outcomes.get(copy.destination())))
                    .toList()).result();
        });
    }

    // Asks the remote even for a copy listed as synced: the remote may have been replaced or emptied since.
    BackupResult sync(BackupId backupId, ProgressListener listener, CancellableTask<?> task) throws Exception {
        return sync(backupId, new RemoteSilence(), listener, task);
    }

    private BackupResult sync(
            BackupId backupId,
            RemoteSilence silence,
            ProgressListener listener,
            CancellableTask<?> task) throws Exception {
        return RecoverySupport.inWorldOf(catalog, operationGate, backupId, task, current -> {
            Optional<DestinationResult> local = RecoverySupport.copy(current, DestinationType.GIT);
            if (local.isEmpty()) {
                return current.result();
            }
            OperationId operationId = OperationId.create();
            report(listener, operationId, current, BackupOperation.SYNC, OperationPhase.PREPARING, 0, 1,
                    "Preparing Git synchronization");
            task.checkpoint();
            DestinationResult synced = upload(current, local.get(), silence, text -> report(listener,
                    operationId, current, BackupOperation.SYNC, OperationPhase.PUBLISHING, 0, 1, text));
            boolean notSent = synced.status() == DestinationStatus.SKIPPED;
            BackupRecord updated = notSent ? current : task.mandatoryCommit(() -> update(backupId, existing ->
                    existing.destination() == DestinationType.GIT && existing.isDurable() ? synced : existing));
            task.checkpoint();
            report(listener, operationId, updated, BackupOperation.SYNC, OperationPhase.COMPLETE, 1, 1,
                    "Git synchronization complete");
            return notSent ? withGit(current, synced) : updated.result();
        });
    }

    private static BackupResult withGit(BackupRecord record, DestinationResult git) {
        return record.withDestinations(record.result().destinations().stream()
                .map(copy -> copy.destination() == DestinationType.GIT ? git : copy)
                .toList()).result();
    }

    List<BackupResult> syncAll(
            WorldId worldId,
            List<BackupId> backupIds,
            ProgressListener listener,
            CancellableTask<?> task) throws Exception {
        if (backupIds.isEmpty()) {
            throw new BackupRecoveryException("Select at least one backup to sync");
        }
        if (backupIds.stream().distinct().count() != backupIds.size()) {
            throw new BackupRecoveryException("The same backup was selected twice");
        }
        List<BackupResult> results = new ArrayList<>();
        RemoteSilence silence = new RemoteSilence();
        while (results.size() < backupIds.size()) {
            List<BackupId> group = backupIds.subList(
                    results.size(), Math.min(results.size() + SYNC_GROUP, backupIds.size()));
            GroupResults together = syncGroup(worldId, group, silence, listener, task);
            for (BackupId backupId : group) {
                if (together.nextGroup().equals(Optional.of(backupId))) {
                    break;
                }
                BackupResult synced = together.synced().get(backupId);
                results.add(synced != null ? synced : syncAlone(worldId, backupId, silence, listener, task));
            }
        }
        return results;
    }

    private record GroupResults(Map<BackupId, BackupResult> synced, Optional<BackupId> nextGroup) {
        private static final GroupResults NONE = new GroupResults(Map.of(), Optional.empty());
    }

    private GroupResults syncGroup(
            WorldId worldId,
            List<BackupId> backupIds,
            RemoteSilence silence,
            ProgressListener listener,
            CancellableTask<?> task) throws Exception {
        if (backupIds.size() < 2) {
            return GroupResults.NONE;
        }
        task.checkpoint();
        try (WorldOperationGate.Permit _ = operationGate.enter(worldId)) {
            task.checkpoint();
            OperationId operationId = OperationId.create();
            List<BackupRecord> records = new ArrayList<>();
            for (BackupId backupId : backupIds) {
                catalog.find(backupId).filter(record -> record.manifest().worldId().equals(worldId))
                        .ifPresent(records::add);
            }
            if (records.size() < 2) {
                return GroupResults.NONE;
            }
            report(listener, operationId, records.getFirst(), BackupOperation.SYNC, OperationPhase.PREPARING, 0, 1,
                    "Preparing Git synchronization");
            task.checkpoint();
            GitGroupSync uploaded = git.syncGroup(worldId, records, silence);
            Map<BackupId, BackupResult> synced = new HashMap<>();
            task.mandatoryCommit(() -> {
                for (BackupId backupId : uploaded.synced()) {
                    synced.put(backupId, update(backupId, copy ->
                            copy.destination() == DestinationType.GIT && copy.isDurable()
                                    ? copy.withState(DestinationStatus.SUCCESS, Optional.empty(), SyncStatus.SYNCED)
                                    : copy).result());
                }
                return null;
            });
            task.checkpoint();
            records.stream().filter(record -> synced.containsKey(record.manifest().backupId())).forEach(record ->
                    report(listener, operationId, record, BackupOperation.SYNC, OperationPhase.COMPLETE, 1, 1,
                            "Git synchronization complete"));
            return new GroupResults(synced, uploaded.nextGroup());
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            task.checkpoint();
            LOGGER.warn("Sync: several backups of world {} could not be uploaded together, so each goes alone: {}",
                    worldId, SafeText.from(failure, "The upload failed", 300));
            return GroupResults.NONE;
        }
    }

    private BackupResult syncAlone(
            WorldId worldId,
            BackupId backupId,
            RemoteSilence silence,
            ProgressListener listener,
            CancellableTask<?> task) throws InterruptedException {
        task.checkpoint();
        try {
            return sync(backupId, silence, listener, task);
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            task.checkpoint();
            String reason = SafeText.from(failure, "The upload failed", 300);
            LOGGER.warn("Sync: backup {} could not be uploaded: {}", backupId, reason);
            return new BackupResult(backupId, worldId,
                    List.of(DestinationResult.failed(DestinationType.GIT, reason)), clock.instant());
        }
    }

    GitConversion convertGit(WorldId worldId, ProgressListener listener, CancellableTask<?> task) throws Exception {
        task.checkpoint();
        try (WorldOperationGate.Permit _ = operationGate.enter(worldId)) {
            task.checkpoint();
            GitConversion conversion = git.convert(worldId, listener);
            task.mandatoryCommit(() -> {
                for (BackupId backupId : conversion.converted()) {
                    catalog.update(backupId, existing -> existing.withDestinations(
                            existing.result().destinations().stream().map(RecoveryHealthOperations::needsUpload).toList()));
                }
                return null;
            });
            task.checkpoint();
            return conversion;
        }
    }

    // An imported copy keeps its state: Sync never uploads it, so nothing could clear a not-synced mark.
    private static DestinationResult needsUpload(DestinationResult copy) {
        boolean uploaded = copy.syncStatus() == SyncStatus.SYNCED || copy.syncStatus() == SyncStatus.PENDING;
        return copy.destination() == DestinationType.GIT && copy.isDurable() && uploaded
                && copy.ownership() == ArtifactOwnership.MANAGED
                ? copy.withState(DestinationStatus.SUCCESS, Optional.empty(), SyncStatus.NOT_SYNCED)
                : copy;
    }

    private RecoveryDestination.Outcome check(BackupRecord record, DestinationResult copy)
            throws InterruptedException {
        try {
            RecoveryDestination.Outcome outcome = destinations.get(copy.destination()).verify(record, copy);
            if (outcome.status() != VerificationStatus.VERIFIED) {
                LOGGER.warn("Verify: the {} copy of backup {} is damaged: {}",
                        copy.destination(), record.manifest().backupId(), outcome.message().orElse(""));
            }
            return outcome;
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            LOGGER.warn("Verify: the {} copy of backup {} could not be checked: {}", copy.destination(),
                    record.manifest().backupId(), SafeText.from(failure, "it cannot be read", 512));
            return new RecoveryDestination.Outcome(VerificationStatus.UNAVAILABLE, Optional.empty());
        }
    }

    private static DestinationResult withWarning(DestinationResult copy, RecoveryDestination.Outcome outcome) {
        return outcome != null && outcome.status() == VerificationStatus.VERIFIED && outcome.message().isPresent()
                ? copy.withState(copy.status(), outcome.message(), copy.syncStatus())
                : copy;
    }

    private DestinationResult upload(BackupRecord record, DestinationResult local, RemoteSilence silence,
            Consumer<String> progress) throws InterruptedException {
        DestinationResult uploaded;
        try {
            uploaded = git.sync(record, local, silence, progress);
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            return local.withState(DestinationStatus.PENDING_SYNC,
                    Optional.of("Git synchronization failed: " + SafeText.from(failure, "Git failed", 512)),
                    SyncStatus.FAILED);
        }
        if (uploaded.status() == DestinationStatus.SKIPPED) {
            return uploaded;
        }
        return switch (uploaded.syncStatus()) {
            case SYNCED, NOT_CONFIGURED ->
                    local.withState(DestinationStatus.SUCCESS, Optional.empty(), uploaded.syncStatus());
            case NOT_SYNCED, PENDING, FAILED -> local.withState(DestinationStatus.PENDING_SYNC,
                    Optional.of(uploaded.message().orElse("Git synchronization must be retried")),
                    uploaded.syncStatus());
        };
    }

    private BackupRecord update(BackupId backupId, UnaryOperator<DestinationResult> change) throws IOException {
        return catalog.update(backupId, existing -> existing.withDestinations(
                        existing.result().destinations().stream().map(change).toList()))
                .orElseThrow(() -> new BackupRecoveryException("This backup left the backup list while it was checked"));
    }

    private static void report(
            ProgressListener listener,
            OperationId operationId,
            BackupRecord record,
            BackupOperation operation,
            OperationPhase phase,
            long completed,
            long total,
            String message) {
        RecoverySupport.report(listener, operationId, record.manifest().worldId(),
                Optional.of(record.manifest().backupId()), operation, phase, completed, total, message);
    }
}
