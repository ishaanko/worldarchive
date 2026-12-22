package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.core.BackupService;
import dev.ishaanko.worldarchive.core.CreateBackupRequest;
import dev.ishaanko.worldarchive.core.DeleteBackupRequest;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.core.RestoreBackupResult;
import dev.ishaanko.worldarchive.importing.BackupImportService;
import dev.ishaanko.worldarchive.importing.ImportPreview;
import dev.ishaanko.worldarchive.importing.ImportSummary;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.GameVersionStamp;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.settings.ClientSettingsAccess;
import dev.ishaanko.worldarchive.storage.git.GitConversion;
import dev.ishaanko.worldarchive.storage.management.CleanupPlan;
import dev.ishaanko.worldarchive.storage.management.CleanupRequest;
import dev.ishaanko.worldarchive.storage.management.CleanupResult;
import dev.ishaanko.worldarchive.storage.management.StorageOverview;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import dev.ishaanko.worldarchive.ui.BackupClientFacade;
import dev.ishaanko.worldarchive.ui.model.BackupBrowserCapabilities;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.BackupWorldEntry;
import dev.ishaanko.worldarchive.ui.model.BackupWorldSelection;
import dev.ishaanko.worldarchive.ui.model.FolderSelectionResult;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The runtime behind the backup screens. Every call returns a stage at once and never throws on the render thread;
 * the disk is read on workers, and nothing here waits for a backup.
 */
final class RuntimeClientFacade implements BackupClientFacade, BackupService, BackupImportService {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private final ServiceGraph graph;
    private final WorldIdentityResolver resolver;
    private final LiveWorldBackups live;
    private final RuntimeNavigation navigation;
    private final Path savesDirectory;
    private final Function<WorldId, Optional<String>> settingsWarning;
    private final BooleanSupplier closed;

    RuntimeClientFacade(
            ServiceGraph graph,
            WorldIdentityResolver resolver,
            LiveWorldBackups live,
            RuntimeNavigation navigation,
            Path savesDirectory,
            Function<WorldId, Optional<String>> settingsWarning,
            BooleanSupplier closed) {
        this.graph = graph;
        this.resolver = resolver;
        this.live = live;
        this.navigation = navigation;
        this.savesDirectory = savesDirectory;
        this.settingsWarning = settingsWarning;
        this.closed = closed;
    }

    @Override
    public BackupService backupService() {
        return this;
    }

    @Override
    public BackupImportService importService() {
        return this;
    }

    @Override
    public CompletionStage<List<BackupWorldEntry>> backupWorlds() {
        return withState(state -> AsyncTasks.supplyChecked(graph.executor(), () ->
                BackupWorldList.build(state.config(), graph.catalog().listAll(), savesDirectory)));
    }

    @Override
    public CompletionStage<BackupWorldContext> resolveWorld(BackupWorldSelection selection) {
        return withState(state -> AsyncTasks.supplyChecked(graph.executor(), () ->
                switch (resolver.resolve(selection)) {
                    case WorldIdentityResolver.Resolution.Resolved resolved -> resolved.world();
                    case WorldIdentityResolver.Resolution.Refused refused ->
                            throw new IllegalStateException(refused.reason());
                }));
    }

    /** The open world is saved by the server first and never copied while it can still change. */
    @Override
    public CompletionStage<BackupResult> createManualBackup(
            BackupWorldContext world, Optional<String> label, ProgressListener progressListener) {
        return withState(state -> {
            if (!resolver.isRegistered(world.worldId(), world.worldDirectory())) {
                return failed(text("screen.worldarchive.runtime.world_unavailable"));
            }
            CreateBackupRequest request;
            switch (TriggerCheck.evaluate(state, resolver.storageIssue(), world, BackupTrigger.MANUAL, label)) {
                case TriggerCheck.Decision.Proceed proceed -> request = proceed.request();
                case TriggerCheck.Decision.Refused refused -> {
                    return failed(refused.message());
                }
            }
            if (busy(world.worldId())) {
                return failed(text("screen.worldarchive.runtime.busy"));
            }
            return switch (live.openWorld(world)) {
                case READY -> live.backUpOpenWorld(state, request, progressListener, graph.gate().enterWork());
                case LOADING -> failed(text("screen.worldarchive.runtime.world_loading"));
                case NOT_OPEN -> {
                    ConfigurationGate.Permit permit = graph.gate().enterWork();
                    CompletionStage<BackupResult> backup =
                            state.coordinator().createBackup(request, progressListener);
                    backup.whenComplete((result, failure) -> state.releaseWhenIdle(permit, request.worldId()));
                    yield backup;
                }
            };
        });
    }

    @Override
    public CompletionStage<BackupBrowserCapabilities> browserCapabilities(BackupWorldContext world) {
        // The folder check reads the disk, and the browser asks every second: never on the render thread.
        return withState(state -> AsyncTasks.supply(graph.executor(), () -> capabilities(world, state)));
    }

    private BackupBrowserCapabilities capabilities(BackupWorldContext world, RuntimeState state) {
        Optional<String> storageIssue = resolver.storageIssue();
        boolean sourceAvailable = BackupWorldList.isWorldFolder(world.worldDirectory())
                && resolver.isRegistered(world.worldId(), world.worldDirectory());
        Optional<BackupBrowserCapabilities.CreateBlock> block = Optional.empty();
        if (TriggerCheck.evaluate(state, storageIssue, world, BackupTrigger.MANUAL, Optional.empty())
                instanceof TriggerCheck.Decision.Refused refused) {
            sourceAvailable &= refused.reason() != TriggerCheck.Reason.IDENTITY_ELSEWHERE;
            block = switch (refused.reason()) {
                case STORAGE_PROBLEM -> Optional.of(BackupBrowserCapabilities.CreateBlock.STORAGE_PROBLEM);
                case WORLD_OFF -> Optional.of(BackupBrowserCapabilities.CreateBlock.WORLD_OFF);
                case TRIGGER_OFF -> Optional.of(BackupBrowserCapabilities.CreateBlock.NO_DESTINATION);
                case GIT_MISSING -> Optional.of(BackupBrowserCapabilities.CreateBlock.GIT_MISSING);
                case IDENTITY_ELSEWHERE -> Optional.empty();
            };
        }
        return new BackupBrowserCapabilities(
                busy(world.worldId()),
                sourceAvailable,
                block,
                state.config().git().enabled() && state.git().remoteConfigured(world.worldId()),
                storageIssue.isEmpty(),
                storageIssue
                        .or(() -> settingsWarning.apply(world.worldId()))
                        .or(() -> live.warning(world.worldId())
                                .map(notice -> RuntimeBackgroundBackupMonitor.text(notice).getString()))
                        .or(() -> state.selector().warning()));
    }

    private boolean busy(WorldId worldId) {
        return graph.busy(worldId) || live.hasPending(worldId);
    }

    @Override
    public CompletionStage<StorageOverview> storageOverview(WorldId worldId) {
        return withState(state -> state.storage().overview(worldId));
    }

    @Override
    public CompletionStage<Boolean> claimStorageReviewNotice(WorldId worldId) {
        if (graph.current().isEmpty()) {
            return CompletableFuture.completedFuture(false);
        }
        return withState(state -> state.storage().claimReviewNotice(worldId));
    }

    @Override
    public CompletionStage<CleanupPlan> prepareCleanup(WorldId worldId) {
        return withState(state -> state.storage().prepareCleanup(worldId));
    }

    /** A plan made before a settings change is refused by the current state. */
    @Override
    public CompletionStage<CleanupResult> applyCleanup(CleanupRequest request) {
        return withPermit(state -> state.storage().applyCleanup(request));
    }

    @Override
    public CompletionStage<Integer> oldFormatGitBackups(WorldId worldId) {
        return withState(state -> state.git().oldFormatSnapshotCount(worldId));
    }

    @Override
    public CompletionStage<GitConversion> convertGitBackups(WorldId worldId, ProgressListener progressListener) {
        return withPermit(state -> state.recovery().convertGitBackups(worldId, progressListener));
    }

    @Override
    public CompletionStage<Void> saveStoragePolicy(WorldId worldId, StoragePolicy policy) {
        return ClientSettingsAccess.service()
                .update(config -> config.withWorld(worldId, world -> world.withStoragePolicy(policy)))
                .thenApply(ignored -> null);
    }

    @Override
    public CompletionStage<Void> openManagedFolder(BackupWorldContext world, Optional<BackupId> selectedBackup) {
        return withState(state -> navigation.openManagedFolder(state, world, selectedBackup));
    }

    @Override
    public void openSettings(Screen returnTo) {
        navigation.openSettings(returnTo);
    }

    @Override
    public CompletableFuture<FolderSelectionResult> pickFolder(String title) {
        return ClientSettingsAccess.pickFolder(title, Optional.empty());
    }

    @Override
    public Optional<GameVersionStamp> runningGameVersion() {
        return RunningGameVersion.current();
    }

    @Override
    public void selectRestoredWorld(Screen returnTo, RestoreBackupResult result) {
        navigation.selectRestoredWorld(returnTo, result);
    }

    @Override
    public void playRestoredWorld(Screen returnTo, RestoreBackupResult result) {
        navigation.playRestoredWorld(returnTo, result);
    }

    /** Opens the open world's backup browser over {@code returnTo}; false while its identity is unknown. */
    boolean openLiveBrowser(Screen returnTo) {
        Optional<BackupWorldContext> world = live.liveWorld();
        if (world.isEmpty() || graph.current().isEmpty()) {
            return false;
        }
        navigation.openBrowser(returnTo, world.get(), this);
        return true;
    }

    @Override
    public CompletionStage<List<BackupRecord>> listBackups(Optional<WorldId> worldId) {
        return withState(state -> state.recovery().listBackups(worldId));
    }

    /**
     * Restores into a new world and registers it before the permit is released. Cancelling cancels the restore, and
     * like it the returned stage completes only once the restore stopped.
     */
    @Override
    public CompletionStage<RestoreBackupResult> restoreBackup(
            RestoreBackupRequest request, ProgressListener progressListener) {
        return withPermit(state -> {
            CompletableFuture<RestoreBackupResult> restore =
                    state.recovery().restoreBackup(request, progressListener).toCompletableFuture();
            CompletableFuture<RestoreBackupResult> registered = new CompletableFuture<>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    return restore.cancel(mayInterruptIfRunning);
                }
            };
            restore.whenComplete((result, failure) -> {
                if (failure != null) {
                    registered.completeExceptionally(failure);
                    return;
                }
                try {
                    register(result);
                } finally {
                    registered.complete(result);
                }
            });
            return registered;
        });
    }

    /** The restored world exists either way; opening it or the world list registers it later. */
    private void register(RestoreBackupResult result) {
        try {
            if (!resolver.register(result.restoredWorldId(), result.restoredWorldDirectory())) {
                LOGGER.warn("The restored world {} could not be registered yet", result.restoredWorldDirectory());
            }
        } catch (RuntimeException registration) {
            LOGGER.warn("The restored world could not be registered yet: {}",
                    SafeText.from(registration, "no reason was given", 300));
        }
    }

    @Override
    public CompletionStage<List<BackupResult>> deleteBackups(
            List<DeleteBackupRequest> requests, ProgressListener progressListener) {
        return withPermit(state -> state.recovery().deleteBackups(requests, progressListener));
    }

    @Override
    public CompletionStage<BackupResult> verifyBackup(BackupId backupId, ProgressListener progressListener) {
        return withPermit(state -> state.recovery().verifyBackup(backupId, progressListener));
    }

    @Override
    public CompletionStage<BackupResult> syncBackup(BackupId backupId, ProgressListener progressListener) {
        return withPermit(state -> state.recovery().syncBackup(backupId, progressListener));
    }

    @Override
    public CompletionStage<List<BackupResult>> syncBackups(
            WorldId worldId, List<BackupId> backupIds, ProgressListener progressListener) {
        return withPermit(state -> state.recovery().syncBackups(worldId, backupIds, progressListener));
    }

    @Override
    public CompletionStage<ImportPreview> previewZip(Path folder) {
        return withState(state -> state.imports().previewZip(folder));
    }

    @Override
    public CompletionStage<ImportPreview> previewGit(String remote) {
        return withState(state -> state.imports().previewGit(remote));
    }

    @Override
    public CompletionStage<ImportPreview> previewLocal() {
        return withState(state -> state.imports().previewLocal());
    }

    /** A preview made before a settings change is unknown to the current state, so the import is refused. */
    @Override
    public CompletionStage<ImportSummary> execute(UUID token, Set<BackupId> selected) {
        return withPermit(state -> state.imports().execute(token, selected))
                // Each imported world gets the remote its backups came from; the import stands even if that fails.
                .thenCompose(summary -> ClientSettingsAccess.service()
                        .connectWorldRemotes(summary.connections())
                        .handle((ignored, failure) -> {
                            if (failure != null) {
                                LOGGER.warn("The backups were imported, but their Git remote could not be saved: {}",
                                        SafeText.from(failure, "no reason was given", 300));
                            }
                            return summary;
                        }));
    }

    @Override
    public CompletionStage<Void> discard(UUID token) {
        return withState(state -> state.imports().discard(token));
    }

    /** A missing state or a failure while starting the call becomes a failed stage whose message the screen shows. */
    private <T> CompletionStage<T> withState(Function<RuntimeState, ? extends CompletionStage<T>> call) {
        Optional<RuntimeState> state = graph.current();
        if (closed.getAsBoolean() || state.isEmpty()) {
            return failed(ClientSettingsAccess.service().unreadable()
                    .map(failure -> text("screen.worldarchive.runtime.settings_unreadable",
                            SafeText.from(failure, "no reason was given", 200)))
                    .orElseGet(() -> text("screen.worldarchive.runtime.loading")));
        }
        try {
            return call.apply(state.get());
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    /** For calls that write into the backup folders: a work permit is held until the stage completes. */
    private <T> CompletionStage<T> withPermit(Function<RuntimeState, ? extends CompletionStage<T>> call) {
        return withState(state -> {
            ConfigurationGate.Permit permit = graph.gate().enterWork();
            try {
                CompletionStage<T> stage = call.apply(state);
                stage.whenComplete((ignored, failure) -> permit.close());
                return stage;
            } catch (RuntimeException failure) {
                permit.close();
                throw failure;
            }
        });
    }

    private static <T> CompletionStage<T> failed(String message) {
        return CompletableFuture.failedFuture(new IllegalStateException(message));
    }

    private static String text(String key, Object... arguments) {
        return Component.translatable(key, arguments).getString();
    }
}
