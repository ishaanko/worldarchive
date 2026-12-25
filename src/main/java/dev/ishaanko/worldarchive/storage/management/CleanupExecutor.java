package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.core.WorldOperationGate;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitSnapshot;
import dev.ishaanko.worldarchive.storage.git.GitStorageException;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.zip.ZipArchiveSize;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// A copy goes only when another copy was proven in this same cleanup and confirmed right before the first deletion, or
// when the preview called it the last one.
// Nothing is deleted from the remote. The catalog changes first, in one write; then the local copies go, and one more
// write lists again any copy that could not be deleted.
final class CleanupExecutor {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");

    private final BackupCatalog catalog;
    private final FileBackupDeletionRegistry deletions;
    private final WorldGitSnapshotStore git;
    private final WorldOperationGate operationGate;
    private final StorageOverviewBuilder overviewBuilder;

    CleanupExecutor(
            BackupCatalog catalog,
            FileBackupDeletionRegistry deletions,
            WorldGitSnapshotStore git,
            WorldOperationGate operationGate,
            StorageOverviewBuilder overviewBuilder) {
        this.catalog = catalog;
        this.deletions = deletions;
        this.git = git;
        this.operationGate = operationGate;
        this.overviewBuilder = overviewBuilder;
    }

    CleanupResult apply(CleanupPlan plan, CleanupRequest request) throws Exception {
        List<CleanupItem> selected = selection(plan, request);
        WorldId worldId = plan.worldId();
        try (WorldOperationGate.Permit _ = operationGate.enter(worldId)) {
            Snapshot before = overviewBuilder.snapshot(worldId);
            if (!before.fingerprint().equals(plan.fingerprint())) {
                throw new IOException("Storage changed after the preview; review cleanup again");
            }
            RemainingCopies copies = new RemainingCopies(git, before, plan.verifiedSafetyFloor());
            boolean mayDownload = copies.mayDownload(selected);
            Map<BackupId, String> failures = new LinkedHashMap<>();
            List<String> warnings = new ArrayList<>();
            copies.proveSafetyFloor();
            List<CleanupItem> items;
            try {
                List<CleanupItem> proven = copies.prove(selected, failures);
                // Nothing slow may come between this and the deletions: each relies on a copy as it is now.
                items = copies.confirm(proven, failures);
                unlist(before, items);
            } catch (Exception stopped) {
                if (mayDownload) {
                    compact(worldId, warnings);
                }
                throw stopped;
            }
            Map<BackupId, Set<DestinationType>> kept = deleteCopies(worldId, before, items, failures);
            relist(before, kept, warnings);
            boolean gitDeleted = items.stream().anyMatch(item -> item.removeGit()
                    && !kept.getOrDefault(item.backupId(), Set.of()).contains(DestinationType.GIT));
            if (gitDeleted || mayDownload) {
                compact(worldId, warnings);
            }
            long after = measureAfter(before, items, kept, warnings);
            overviewBuilder.recordSample(worldId, after);
            return new CleanupResult(before.totalBytes(), after, failures,
                    warnings.isEmpty() ? Optional.empty() : Optional.of(String.join(" ", warnings)));
        }
    }

    private static List<CleanupItem> selection(CleanupPlan plan, CleanupRequest request) throws IOException {
        Set<BackupId> planned = plan.items().stream().map(CleanupItem::backupId).collect(Collectors.toSet());
        if (!planned.containsAll(request.selectedBackups())) {
            throw new IOException("The cleanup selection does not match its preview; review cleanup again");
        }
        Set<BackupId> gitGroup = plan.items().stream()
                .filter(item -> item.removeGit() && plan.protectedBackups().contains(item.backupId()))
                .map(CleanupItem::backupId)
                .collect(Collectors.toSet());
        boolean partOfGroup = request.selectedBackups().stream().anyMatch(gitGroup::contains);
        if (partOfGroup && !request.selectedBackups().containsAll(gitGroup)) {
            throw new IOException("Select every protected backup whose local Git copy is offered, or none of them");
        }
        return plan.items().stream().filter(item -> request.selectedBackups().contains(item.backupId())).toList();
    }

    private void unlist(Snapshot snapshot, List<CleanupItem> items) throws IOException {
        Map<BackupId, UnaryOperator<Optional<BackupRecord>>> changes = new LinkedHashMap<>();
        items.forEach(item -> changes.put(item.backupId(), current -> current
                .map(record -> withoutCopies(snapshot, record, item))
                .filter(record -> record.result().hasCopy())));
        Map<BackupId, Optional<BackupRecord>> after = catalog.updateAll(changes);
        deletions.mark(after.entrySet().stream()
                .filter(entry -> entry.getValue().isEmpty())
                .map(Map.Entry::getKey)
                .toList());
    }

    private BackupRecord withoutCopies(Snapshot snapshot, BackupRecord record, CleanupItem item) {
        BackupId backupId = record.manifest().backupId();
        boolean zipOnDisk = snapshot.zipArchives().containsKey(backupId) && !item.removeZip();
        GitSnapshot local = item.removeGit() ? null : snapshot.localGitSnapshots().get(backupId);
        boolean gitStaysListed = keepsRemoteCopy(snapshot, backupId) || local != null;
        Map<DestinationType, DestinationResult> kept = new EnumMap<>(DestinationType.class);
        record.result().destinations().stream()
                .filter(destination -> !destination.isDurable() || switch (destination.destination()) {
                    case GIT -> gitStaysListed || destination.syncStatus() == SyncStatus.SYNCED && !item.removeGit();
                    case ZIP -> zipOnDisk;
                })
                .forEach(destination -> kept.put(destination.destination(), destination));
        DestinationResult gitCopy = kept.get(DestinationType.GIT);
        if (local != null && (gitCopy == null || !gitCopy.isDurable())) {
            // Git failed after it had published this snapshot, which was proven above and may now be the only copy.
            kept.put(DestinationType.GIT, DestinationResult.success(DestinationType.GIT, local.refName())
                    .withVerification(VerificationStatus.VERIFIED)
                    .withSync(git.remoteConfigured(local.worldId())
                            ? SyncStatus.NOT_SYNCED
                            : SyncStatus.NOT_CONFIGURED));
        }
        return record.withDestinations(kept.values());
    }

    // A failed delete keeps its copy even when the file seems gone: a drive that is away cannot show that it is.
    private Map<BackupId, Set<DestinationType>> deleteCopies(
            WorldId worldId,
            Snapshot snapshot,
            List<CleanupItem> items,
            Map<BackupId, String> failures) {
        Map<BackupId, Set<DestinationType>> kept = new LinkedHashMap<>();
        for (CleanupItem item : items) {
            if (item.removeGit()) {
                try {
                    join(git.deleteLocalSnapshot(worldId, item.backupId()));
                } catch (Exception failure) {
                    keep(kept, failures, item.backupId(), DestinationType.GIT, failure);
                }
            }
            ZipArchiveSize archive = snapshot.zipArchives().get(item.backupId());
            if (item.removeZip() && archive != null) {
                try {
                    snapshot.zipStore().delete(archive.archivePath());
                } catch (IOException failure) {
                    keep(kept, failures, item.backupId(), DestinationType.ZIP, failure);
                }
            }
        }
        return kept;
    }

    private static void keep(
            Map<BackupId, Set<DestinationType>> kept,
            Map<BackupId, String> failures,
            BackupId backupId,
            DestinationType type,
            Exception failure) {
        kept.computeIfAbsent(backupId, ignored -> EnumSet.noneOf(DestinationType.class)).add(type);
        failures.merge(backupId, SafeText.from(failure, "The copy could not be deleted", 300), (first, second) ->
                first + " " + second);
    }

    // Each write is tried even when the other fails.
    private void relist(Snapshot snapshot, Map<BackupId, Set<DestinationType>> kept, List<String> warnings) {
        if (kept.isEmpty()) {
            return;
        }
        Map<BackupId, UnaryOperator<Optional<BackupRecord>>> changes = new LinkedHashMap<>();
        kept.forEach((backupId, types) -> {
            BackupRecord previous = snapshot.record(backupId).orElseThrow();
            changes.put(backupId, current -> Optional.of(withCopiesOf(current, previous, types)));
        });
        boolean unmarked = unmark(kept.keySet());
        try {
            catalog.updateAll(changes);
        } catch (IOException failure) {
            String next = unmarked
                    ? "use Import > Find Stored Backups to list them again."
                    : "their files are kept, but they are still marked deleted. Remove their lines, which the game"
                            + " log names, from deleted-backups.txt, then use Import > Find Stored Backups.";
            warnings.add("Some copies that could not be deleted are no longer listed ("
                    + SafeText.from(failure, "the backup list could not be saved", 300) + "); " + next);
        }
    }

    private boolean unmark(Set<BackupId> backupIds) {
        try {
            deletions.unmark(backupIds);
            return true;
        } catch (IOException failure) {
            LOGGER.warn("Backups {} kept a copy but are still marked deleted, so a rebuild of the backup list"
                    + " will not list them again: {}", backupIds, failure.toString());
            return false;
        }
    }

    private static BackupRecord withCopiesOf(
            Optional<BackupRecord> current,
            BackupRecord previous,
            Set<DestinationType> types) {
        Map<DestinationType, DestinationResult> destinations = new EnumMap<>(DestinationType.class);
        current.ifPresent(record -> record.result().destinations()
                .forEach(destination -> destinations.put(destination.destination(), destination)));
        previous.result().destinations().stream()
                .filter(destination -> types.contains(destination.destination()))
                .forEach(destination -> destinations.put(destination.destination(), destination));
        return previous.withDestinations(destinations.values());
    }

    private void compact(WorldId worldId, List<String> warnings) {
        try {
            git.compactNow(worldId);
        } catch (IOException | UncheckedIOException | GitStorageException failure) {
            LOGGER.warn("Git could not free the space of old backups of world {}: {}", worldId, failure.toString());
            warnings.add("Git could not free all unused space yet ("
                    + SafeText.from(failure, "Git failed", 300) + "); the next cleanup or delete tries again.");
        }
    }

    private long measureAfter(
            Snapshot before,
            List<CleanupItem> items,
            Map<BackupId, Set<DestinationType>> kept,
            List<String> warnings) {
        long zipBytes = before.zipBytes();
        for (CleanupItem item : items) {
            boolean zipDeleted = item.removeZip()
                    && !kept.getOrDefault(item.backupId(), Set.of()).contains(DestinationType.ZIP);
            zipBytes -= zipDeleted ? item.exactZipBytes() : 0;
        }
        long gitBytes = before.gitBytes();
        try {
            gitBytes = overviewBuilder.repositoryBytes(before.world().worldId());
        } catch (IOException | ArithmeticException failure) {
            warnings.add("The space used after cleanup could not be measured ("
                    + SafeText.from(failure, "the Git folder cannot be read", 300) + ").");
        }
        return Math.max(0, zipBytes) + gitBytes;
    }

    private static boolean keepsRemoteCopy(Snapshot snapshot, BackupId backupId) {
        return snapshot.record(backupId).filter(Snapshot::synchronizedRemoteCopy).isPresent();
    }

    // Not interruptible, so a started delete always reports its outcome.
    private static <T> T join(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw failure;
        }
    }
}
