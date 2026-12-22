package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.catalog.FileBackupCatalog;
import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.config.DefaultDestinations;
import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.config.WorldIdentityStore;
import dev.ishaanko.worldarchive.core.FileSystemBackupCaptureFactory;
import dev.ishaanko.worldarchive.core.FileWorldInventoryStore;
import dev.ishaanko.worldarchive.core.LockingWorldOperationGate;
import dev.ishaanko.worldarchive.core.SerializedBackupCoordinator;
import dev.ishaanko.worldarchive.importing.FileBackupImportService;
import dev.ishaanko.worldarchive.importing.FileImportSourceRegistry;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.recovery.BackupRecoveryService;
import dev.ishaanko.worldarchive.recovery.RestoredWorldMetadataFinalizer;
import dev.ishaanko.worldarchive.storage.git.GitBackendSettings;
import dev.ishaanko.worldarchive.storage.git.SystemGitCommandRunner;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.management.FileStorageHistoryStore;
import dev.ishaanko.worldarchive.storage.management.ManagedStorageService;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupBackend;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStoreResolver;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * WorldArchive's backup engine. It keeps what lives as long as the game and builds a {@link RuntimeState} from each
 * version of the settings; older states are closed once no work holds a {@link ConfigurationGate} permit.
 */
public final class ServiceGraph {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");

    private static final int MESSAGE_LIMIT = 512;

    private final DefaultDestinations defaults;

    private final FileBackupCatalog catalog;

    private final FileWorldInventoryStore inventories;

    private final FileSystemBackupCaptureFactory captures;

    private final WorldIdentityStore identities = new WorldIdentityStore();

    private final FileImportSourceRegistry importSources;

    private final FileBackupDeletionRegistry deletions;

    private final FileStorageHistoryStore history;

    private final LockingWorldOperationGate captureMutex = new LockingWorldOperationGate();

    private final LockingWorldOperationGate operationGate = new LockingWorldOperationGate();

    private final RestoredWorldMetadataFinalizer finalizer;

    private final ExecutorService executor;

    private final Clock clock;

    private final ConfigurationGate gate;

    // Written under this object's lock, read without it every client tick.
    private volatile RuntimeState current;

    // Guarded by this: every state that is not closed yet.
    private final List<RuntimeState> open = new ArrayList<>();

    private boolean closed;

    /**
     * @param executor runs all background work; {@link #shutdown} stops it
     * @param clock its zone decides the local days of the storage history and of once-a-day Git uploads
     */
    public ServiceGraph(
            Path storageRoot,
            FileSystemBackupCaptureFactory captures,
            RestoredWorldMetadataFinalizer finalizer,
            ExecutorService executor,
            Clock clock) {
        Path root = storageRoot.toAbsolutePath().normalize();
        this.captures = captures;
        this.finalizer = finalizer;
        this.executor = executor;
        this.clock = clock;
        this.defaults = new DefaultDestinations(root);
        this.catalog = new FileBackupCatalog(root.resolve("catalog.json"));
        this.inventories = new FileWorldInventoryStore(root.resolve("inventories"));
        this.importSources = new FileImportSourceRegistry(root.resolve("import-sources.json"));
        this.deletions = new FileBackupDeletionRegistry(root.resolve("deleted-backups.txt"));
        this.history = new FileStorageHistoryStore(root.resolve("storage-history"));
        // The last permit may be released on the render thread, and closing a state deletes its
        // import previews, so a worker closes the retired states.
        this.gate = new ConfigurationGate(() -> AsyncTasks.run(executor, this::closeRetiredStates));
    }

    /** Empty until the settings first load. */
    public Optional<RuntimeState> current() {
        return Optional.ofNullable(current);
    }

    /** Routes new work to the settings' services; empty when the settings did not change. */
    public synchronized Optional<RuntimeState> install(WorldArchiveConfig config) {
        if (closed) {
            throw new IllegalStateException("WorldArchive is shutting down");
        }
        WorldArchiveConfig resolved = defaults.resolve(config);
        if (current != null && current.config().equals(resolved)) {
            return Optional.empty();
        }
        RuntimeState state = build(resolved);
        current = state;
        open.add(state);
        return Optional.of(state);
    }

    /**
     * Checks the Git tools unless {@code previous} did with the same Git settings, and scans the backup folders into
     * the catalog only when they changed. The scan holds a work permit, so the folders cannot move under it.
     */
    public CompletionStage<Void> prime(Optional<RuntimeState> previous, RuntimeState state) {
        CompletableFuture<Void> tools = previous
                .filter(before -> before.config().git().equals(state.config().git())
                        && before.selector().gitTools() != RuntimeDestinationSelector.GitTools.UNCHECKED)
                .map(before -> {
                    state.selector().gitTools(before.selector().gitTools());
                    return CompletableFuture.<Void>completedFuture(null);
                })
                .orElseGet(() -> checkGitTools(state).toCompletableFuture());
        if (previous.filter(before -> before.storagePaths().equals(state.storagePaths())).isPresent()) {
            return tools;
        }
        ConfigurationGate.Permit permit = gate.enterSettingsWork();
        CompletableFuture<Void> scan = state.imports().rebuildLocal().handle((summary, failure) -> {
            if (failure != null) {
                LOGGER.warn("WorldArchive could not list the backups in its folders: {}",
                        SafeText.from(failure, "the folders could not be read", MESSAGE_LIMIT));
            } else if (summary.conflicts() > 0 || summary.issues() > 0) {
                LOGGER.warn("WorldArchive listed the backups in its folders with problems: {}", summary.message());
            }
            return (Void) null;
        }).toCompletableFuture();
        scan.whenComplete((ignored, failure) -> permit.close());
        return CompletableFuture.allOf(tools, scan);
    }

    public CompletionStage<Void> checkGitTools(RuntimeState state) {
        if (!state.config().git().enabled()) {
            state.selector().gitTools(RuntimeDestinationSelector.GitTools.TURNED_OFF);
            return CompletableFuture.completedFuture(null);
        }
        return state.git().probeTools().handle((health, failure) -> {
            if (failure != null) {
                LOGGER.warn("WorldArchive could not check Git: {}",
                        SafeText.from(failure, "the check failed", MESSAGE_LIMIT));
                state.selector().gitTools(RuntimeDestinationSelector.GitTools.CHECK_FAILED);
            } else {
                state.selector().gitTools(health.available()
                        ? RuntimeDestinationSelector.GitTools.AVAILABLE
                        : RuntimeDestinationSelector.GitTools.MISSING);
            }
            return null;
        });
    }

    /**
     * Admits a settings change before it is saved; the returned release runs once it was published.
     *
     * @throws IllegalStateException when backup work runs or the catalog cannot be read
     * @throws IllegalArgumentException when the change would move a folder away from its backups
     */
    public Runnable admitSettingsChange(WorldArchiveConfig config) {
        Optional<RuntimeState> state = current();
        if (state.isEmpty()) {
            return () -> { };
        }
        RuntimeStoragePaths before = state.get().storagePaths();
        RuntimeStoragePaths after = RuntimeStoragePaths.from(defaults.resolve(config));
        if (before.equals(after)) {
            return () -> { };
        }
        ConfigurationGate.Permit permit = gate.enterFolderChange();
        try {
            RuntimeDestinationPathGuard.requireAllowed(before, after, catalog.listAll());
            return permit::close;
        } catch (IOException failure) {
            permit.close();
            throw new IllegalStateException("The backup folders cannot change now, because the backup list could"
                    + " not be read: " + SafeText.from(failure, "no reason was given", MESSAGE_LIMIT), failure);
        } catch (RuntimeException failure) {
            permit.close();
            throw failure;
        }
    }

    public boolean busy(WorldId worldId) {
        return openStates().stream().anyMatch(state -> state.coordinator().isBusy(worldId));
    }

    /** Releases every state; work already running is not stopped here. */
    public void close() {
        List<RuntimeState> closing;
        synchronized (this) {
            closed = true;
            current = null;
            closing = List.copyOf(open);
            open.clear();
        }
        closing.forEach(ServiceGraph::closeQuietly);
    }

    /**
     * Stops at quit, after the caller waited for the work permits. Unfinished work is interrupted, which stops its
     * Git processes and removes partial files. Waits for the workers, because the game exits right after and would
     * cut that cleanup off. True when every worker ended.
     */
    public boolean shutdown(boolean workFinished, Duration grace) throws InterruptedException {
        close();
        executor.shutdown();
        if (workFinished && executor.awaitTermination(grace.toNanos(), TimeUnit.NANOSECONDS)) {
            return true;
        }
        executor.shutdownNow();
        return executor.awaitTermination(grace.toNanos(), TimeUnit.NANOSECONDS);
    }

    public ConfigurationGate gate() {
        return gate;
    }

    public FileBackupCatalog catalog() {
        return catalog;
    }

    public WorldIdentityStore identities() {
        return identities;
    }

    public FileSystemBackupCaptureFactory captures() {
        return captures;
    }

    public ExecutorService executor() {
        return executor;
    }

    private synchronized List<RuntimeState> openStates() {
        return List.copyOf(open);
    }

    private void closeRetiredStates() {
        List<RuntimeState> retired;
        synchronized (this) {
            retired = open.stream().filter(state -> state != current).toList();
            open.removeAll(retired);
        }
        retired.forEach(ServiceGraph::closeQuietly);
    }

    private static void closeQuietly(RuntimeState state) {
        try {
            state.close();
        } catch (RuntimeException exception) {
            LOGGER.warn("WorldArchive could not release old services: {}",
                    SafeText.from(exception, "they could not be closed", MESSAGE_LIMIT));
        }
    }

    // A folder whose place cannot be read counts as chosen by the player, so a backup never creates it.
    private FolderOrigin origin(Path folder) {
        try {
            return defaults.origin(folder);
        } catch (IOException unreadable) {
            return FolderOrigin.CHOSEN;
        }
    }

    private RuntimeState build(WorldArchiveConfig config) {
        RuntimeStoragePaths paths = RuntimeStoragePaths.from(config);
        WorldGitSnapshotStore git = new WorldGitSnapshotStore(
                GitBackendSettings.from(config.git(), origin(paths.gitRepository()), clock),
                config.worlds().stream()
                        .filter(world -> world.remoteUrl().isPresent())
                        .collect(Collectors.toUnmodifiableMap(WorldConfig::worldId, world -> world.remoteUrl().get())),
                new SystemGitCommandRunner(),
                executor);
        ZipBackupStoreResolver zipStores = new RuntimeZipBackupStores(paths, this::origin);
        RuntimeDestinationSelector selector =
                new RuntimeDestinationSelector(config, List.of(git, new ZipBackupBackend(zipStores)));
        Set<WorldId> configuredWorlds = config.worlds().stream()
                .map(WorldConfig::worldId)
                .collect(Collectors.toUnmodifiableSet());
        return new RuntimeState(
                config,
                paths,
                git,
                selector,
                new SerializedBackupCoordinator(
                        catalog, captures, inventories, selector, captureMutex, operationGate, executor, clock),
                new BackupRecoveryService(
                        catalog, git, zipStores, importSources, deletions, identities, finalizer, executor,
                        operationGate, clock),
                new FileBackupImportService(
                        catalog, importSources, deletions, git, zipStores, () -> configuredWorlds, operationGate,
                        executor, clock),
                new ManagedStorageService(
                        () -> config, catalog, deletions, git, zipStores, history, operationGate, executor, clock,
                        clock.getZone()));
    }
}
