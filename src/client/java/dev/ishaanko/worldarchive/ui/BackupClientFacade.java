package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.core.BackupService;
import dev.ishaanko.worldarchive.core.RestoreBackupResult;
import dev.ishaanko.worldarchive.importing.BackupImportService;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.GameVersionStamp;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitConversion;
import dev.ishaanko.worldarchive.storage.management.CleanupPlan;
import dev.ishaanko.worldarchive.storage.management.CleanupRequest;
import dev.ishaanko.worldarchive.storage.management.CleanupResult;
import dev.ishaanko.worldarchive.storage.management.StorageOverview;
import dev.ishaanko.worldarchive.ui.model.BackupBrowserCapabilities;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.BackupWorldEntry;
import dev.ishaanko.worldarchive.ui.model.BackupWorldSelection;
import dev.ishaanko.worldarchive.ui.model.FolderSelectionResult;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import net.minecraft.client.gui.screens.Screen;

public interface BackupClientFacade {
    BackupService backupService();

    BackupImportService importService();

    CompletionStage<List<BackupWorldEntry>> backupWorlds();

    CompletionStage<BackupWorldContext> resolveWorld(BackupWorldSelection selection);

    CompletionStage<BackupResult> createManualBackup(
            BackupWorldContext world, Optional<String> label, ProgressListener progressListener);

    CompletionStage<BackupBrowserCapabilities> browserCapabilities(BackupWorldContext world);

    CompletionStage<StorageOverview> storageOverview(WorldId worldId);

    CompletionStage<Boolean> claimStorageReviewNotice(WorldId worldId);

    CompletionStage<CleanupPlan> prepareCleanup(WorldId worldId);

    CompletionStage<CleanupResult> applyCleanup(CleanupRequest request);

    CompletionStage<Void> saveStoragePolicy(WorldId worldId, StoragePolicy policy);

    CompletionStage<Integer> oldFormatGitBackups(WorldId worldId);

    CompletionStage<GitConversion> convertGitBackups(WorldId worldId, ProgressListener progressListener);

    CompletionStage<Void> openManagedFolder(BackupWorldContext world, Optional<BackupId> selectedBackup);

    void openSettings(Screen returnTo);

    CompletableFuture<FolderSelectionResult> pickFolder(String title);

    Optional<GameVersionStamp> runningGameVersion();

    void selectRestoredWorld(Screen returnTo, RestoreBackupResult result);

    void playRestoredWorld(Screen returnTo, RestoreBackupResult result);
}
