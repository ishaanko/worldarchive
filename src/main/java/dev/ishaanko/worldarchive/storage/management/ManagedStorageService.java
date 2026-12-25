package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.core.ConfirmationLedger;
import dev.ishaanko.worldarchive.core.WorldOperationGate;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStoreResolver;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import java.io.IOException;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

public final class ManagedStorageService {
    private final Executor executor;
    private final Clock clock;
    private final WorldGitSnapshotStore git;
    private final StorageOverviewBuilder overviewBuilder;
    private final CleanupPlanner cleanupPlanner;
    private final CleanupExecutor cleanupExecutor;

    private final ConfirmationLedger<WorldId, CleanupPlan> confirmations =
            new ConfirmationLedger<>(CleanupPlan::expiresAt);

    public ManagedStorageService(
            Supplier<WorldArchiveConfig> config,
            BackupCatalog catalog,
            FileBackupDeletionRegistry deletions,
            WorldGitSnapshotStore git,
            ZipBackupStoreResolver zipStores,
            FileStorageHistoryStore history,
            WorldOperationGate operationGate,
            Executor executor,
            Clock clock,
            ZoneId zoneId) {
        this.executor = executor;
        this.clock = clock;
        this.git = git;
        this.overviewBuilder = new StorageOverviewBuilder(config, catalog, git, zipStores, history, clock, zoneId);
        this.cleanupExecutor = new CleanupExecutor(catalog, deletions, git, operationGate, overviewBuilder);
        this.cleanupPlanner = new CleanupPlanner(clock, zoneId);
    }

    public CompletionStage<StorageOverview> overview(WorldId worldId) {
        return AsyncTasks.supplyChecked(executor, () -> {
            Snapshot snapshot = overviewBuilder.snapshot(worldId);
            overviewBuilder.recordSample(worldId, snapshot.totalBytes());
            return overviewBuilder.build(snapshot);
        });
    }

    public CompletionStage<CleanupPlan> prepareCleanup(WorldId worldId) {
        return AsyncTasks.supplyChecked(executor, () -> {
            Snapshot snapshot = overviewBuilder.snapshot(worldId);
            if (!snapshot.world().storagePolicy().budgetEnabled()) {
                throw new IOException("Configure a storage budget before reviewing cleanup");
            }
            CleanupPlan plan = cleanupPlanner.prepare(
                    worldId, snapshot, () -> AsyncTasks.await(git.remoteSnapshotCommits(worldId)));
            confirmations.expireStaleEntries(clock.instant());
            confirmations.put(worldId, plan);
            return plan;
        });
    }

    public CompletionStage<Boolean> claimReviewNotice(WorldId worldId) {
        Optional<WorldConfig> limited = overviewBuilder.world(worldId)
                .filter(world -> world.storagePolicy().budgetEnabled());
        return limited.isEmpty()
                ? CompletableFuture.completedFuture(false)
                : AsyncTasks.supplyChecked(executor, () -> overviewBuilder.reviewRecommended(limited.get()));
    }

    public CompletionStage<CleanupResult> applyCleanup(CleanupRequest request) {
        return AsyncTasks.supplyChecked(executor, () -> {
            CleanupPlan plan = confirmations.claimMatching(
                            clock.instant(), candidate -> candidate.confirmationToken().equals(request.confirmationToken()))
                    .orElseThrow(() -> new IOException("Cleanup confirmation is invalid, expired, or already used"));
            return cleanupExecutor.apply(plan, request);
        });
    }
}
