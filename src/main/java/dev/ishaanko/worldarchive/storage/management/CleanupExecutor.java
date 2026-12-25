package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.core.WorldOperationGate;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitSnapshot;
import dev.ishaanko.worldarchive.storage.git.GitVerification;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.zip.ZipArchiveSize;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import java.io.IOException;
import java.nio.file.Files;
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

// A copy goes only when another copy was proven in this same cleanup, or when the preview called it the last one.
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
            DestinationType floorCopy = requireVerifiedSafetyFloor(before, plan.verifiedSafetyFloor());
            Optional<BackupId> provenZip = Optional.of(plan.verifiedSafetyFloor())
                    .filter(ignored -> floorCopy == DestinationType.ZIP);
            Map<BackupId, String> failures = new LinkedHashMap<>();
            List<CleanupItem> candidates = withRemoteCopies(worldId, before, selected, failures);
            List<CleanupItem> items = withProvenCopies(before, candidates, provenZip, failures);
            unlist(before, items);
            Map<BackupId, Set<DestinationType>> kept = deleteCopies(worldId, before, items, failures);
            List<String> warnings = new ArrayList<>();
            relist(before, kept, warnings);
            boolean gitDeleted = items.stream().anyMatch(item -> item.removeGit()
                    && !kept.getOrDefault(item.backupId(), Set.of()).contains(DestinationType.GIT));
            boolean downloaded = candidates.stream().anyMatch(item ->
                    RemainingCopy.of(before, item) == RemainingCopy.REMOTE_ONLY);
            if (gitDeleted || downloaded) {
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

    private DestinationType requireVerifiedSafetyFloor(Snapshot snapshot, BackupId safetyFloor) throws Exception {
        BackupRecord record = snapshot.record(safetyFloor).orElseThrow(() -> unverifiedFloor());
        if (snapshot.zipArchives().containsKey(safetyFloor) && verified(record, DestinationType.ZIP)
                && zipIsIntact(snapshot, safetyFloor)) {
            return DestinationType.ZIP;
        }
        if (snapshot.localGitSnapshots().containsKey(safetyFloor) && verified(record, DestinationType.GIT)
                && AsyncTasks.await(git.verifyCurrentSnapshot(snapshot.world().worldId(), safetyFloor)).valid()) {
            return DestinationType.GIT;
        }
        throw unverifiedFloor();
    }

    // Which copy the preview promised to keep.
    private enum RemainingCopy {
        NONE, ZIP, LOCAL_GIT, REMOTE_AND_LOCAL_GIT, REMOTE_ONLY;

        static RemainingCopy of(Snapshot snapshot, CleanupItem item) {
            if (item.removesRestorePoint()) {
                return NONE;
            }
            if (!item.removeZip()
                    && CleanupPlanner.keepsIntactZip(snapshot, snapshot.record(item.backupId()).orElseThrow())) {
                return ZIP;
            }
            if (!snapshot.localGitSnapshots().containsKey(item.backupId())) {
                return REMOTE_ONLY;
            }
            return item.removeGit() ? REMOTE_AND_LOCAL_GIT : LOCAL_GIT;
        }
    }

    // An item whose remaining copy cannot be proven loses nothing.
    private List<CleanupItem> withProvenCopies(
            Snapshot snapshot,
            List<CleanupItem> items,
            Optional<BackupId> provenZip,
            Map<BackupId, String> failures) throws InterruptedException {
        List<CleanupItem> proven = new ArrayList<>();
        for (CleanupItem item : items) {
            BackupId backupId = item.backupId();
            BackupManifest manifest = snapshot.record(backupId).orElseThrow().manifest();
            Optional<String> problem = switch (RemainingCopy.of(snapshot, item)) {
                case NONE -> Optional.empty();
                case ZIP -> provenZip.filter(backupId::equals).isPresent() || zipIsIntact(snapshot, backupId)
                        ? Optional.empty()
                        : Optional.of("The ZIP copy of this backup is damaged or cannot be read, so its local Git copy"
                                + " was not deleted. Verify this backup, then review cleanup again.");
                case LOCAL_GIT -> problemOf(() -> proveLocalGit(manifest),
                        "The local Git copy of this backup could not be verified, so its ZIP was not deleted");
                case REMOTE_AND_LOCAL_GIT -> problemOf(() -> completeRemoteCopy(manifest),
                        "The copy on the Git remote could not be confirmed as complete, so nothing of this backup was"
                                + " deleted");
                case REMOTE_ONLY -> problemOf(() -> downloadAndCompleteRemoteCopy(manifest),
                        "The copy on the Git remote could not be downloaded and verified, so nothing of this backup was"
                                + " deleted");
            };
            problem.ifPresentOrElse(reason -> failures.put(backupId, reason), () -> proven.add(item));
        }
        return proven;
    }

    private interface Proof {
        void run() throws Exception;
    }

    private static Optional<String> problemOf(Proof proof, String consequence) throws InterruptedException {
        try {
            proof.run();
            return Optional.empty();
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            return Optional.of(consequence + ". " + SafeText.from(failure, "Git failed", 500));
        }
    }

    private void proveLocalGit(BackupManifest manifest) throws Exception {
        GitVerification local = AsyncTasks.await(git.verifyCurrentSnapshot(manifest.worldId(), manifest.backupId()));
        if (!local.valid()) {
            throw new IOException(local.message());
        }
        if (!local.manifest().equals(Optional.of(manifest))) {
            throw new IOException("It holds a different backup than the backup list says");
        }
    }

    // A remote can keep a branch and lose its Git LFS objects, which only an upload asks for. The local copy is read in
    // full first, so that a damaged object is never what repairs the remote.
    private void completeRemoteCopy(BackupManifest manifest) throws Exception {
        AsyncTasks.await(git.verifyRestorableSnapshot(manifest.worldId(), manifest.backupId(), manifest));
        DestinationResult uploaded = AsyncTasks.await(git.syncSnapshot(manifest.worldId(), manifest.backupId()));
        if (uploaded.syncStatus() != SyncStatus.SYNCED) {
            throw new IOException(uploaded.message().orElse("The upload did not finish"));
        }
    }

    // Git LFS downloads only the objects that no other local backup has. The upload covers those, so both are needed.
    private void downloadAndCompleteRemoteCopy(BackupManifest manifest) throws Exception {
        completeRemoteCopy(manifest);
        AsyncTasks.await(git.deleteLocalSnapshot(manifest.worldId(), manifest.backupId()));
    }

    private static boolean zipIsIntact(Snapshot snapshot, BackupId backupId) {
        try {
            return snapshot.zipStore().verify(snapshot.zipArchives().get(backupId).archivePath()).valid();
        } catch (IOException unreadable) {
            return false;
        }
    }

    // An item whose promised remote copy is gone, or cannot be checked, loses nothing.
    private List<CleanupItem> withRemoteCopies(
            WorldId worldId,
            Snapshot snapshot,
            List<CleanupItem> selected,
            Map<BackupId, String> failures) throws InterruptedException {
        List<CleanupItem> relying = selected.stream()
                .filter(item -> keepsRemoteCopy(snapshot, item.backupId()))
                .toList();
        // Without a local repository there is no commit to compare; the download that follows creates one.
        boolean onlyDownloads = git.remoteConfigured(worldId) && !Files.isDirectory(git.repositoryFor(worldId));
        if (relying.isEmpty() || onlyDownloads) {
            return selected;
        }
        Map<BackupId, String> commits;
        try {
            commits = git.remoteConfigured(worldId) ? AsyncTasks.await(git.remoteSnapshotCommits(worldId)) : Map.of();
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception unreachable) {
            String reason = "The Git remote could not be reached, so nothing of this backup was deleted ("
                    + SafeText.from(unreachable, "no answer", 300) + "). Connect to the network and review cleanup again.";
            relying.forEach(item -> failures.put(item.backupId(), reason));
            return selected.stream().filter(item -> !relying.contains(item)).toList();
        }
        List<CleanupItem> confirmed = new ArrayList<>(selected);
        for (CleanupItem item : relying) {
            Optional<String> remote = Optional.ofNullable(commits.get(item.backupId()));
            GitSnapshot local = snapshot.localGitSnapshots().get(item.backupId());
            if (remote.filter(commit -> local == null || local.commitId().equals(commit)).isEmpty()) {
                failures.put(item.backupId(), git.remoteConfigured(worldId)
                        ? "The Git remote no longer has this backup, so nothing of it was deleted. Review cleanup again."
                        : "This world has no Git remote in its settings, so the copy there cannot be checked and"
                                + " nothing of this backup was deleted.");
                confirmed.remove(item);
            }
        }
        return confirmed;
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
            join(git.compactCurrentStorage(worldId));
        } catch (Exception failure) {
            warnings.add("The backups were deleted, but Git could not free their space yet ("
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

    private static boolean verified(BackupRecord record, DestinationType type) {
        return record.result().destination(type)
                .filter(destination -> destination.verificationStatus() == VerificationStatus.VERIFIED)
                .isPresent();
    }

    private static IOException unverifiedFloor() {
        return new IOException("The newest verified backup could not be verified again, so nothing was deleted."
                + " Verify it, then review cleanup again.");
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
