package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.catalog.FileBackupCatalog;
import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.config.DefaultDestinations;
import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.config.WorldIdentityStore;
import dev.ishaanko.worldarchive.core.ExitRecord;
import dev.ishaanko.worldarchive.core.FileSystemBackupCaptureFactory;
import dev.ishaanko.worldarchive.core.FileWorldInventoryStore;
import dev.ishaanko.worldarchive.core.LockingWorldOperationGate;
import dev.ishaanko.worldarchive.core.SerializedBackupCoordinator;
import dev.ishaanko.worldarchive.importing.FileBackupImportService;
import dev.ishaanko.worldarchive.importing.FileImportSourceRegistry;
import dev.ishaanko.worldarchive.model.BackupRecord;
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
import dev.ishaanko.worldarchive.support.LockedFile;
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
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ServiceGraph {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final int MESSAGE_LIMIT = 512;
    private final DefaultDestinations defaults;
    private final FileBackupCatalog catalog;
    private final LockedFile catalogLock;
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
    // Only the scan and the cleanup of a start, so stopping them reaches no other task or Git process.
    private final ExecutorService startWork = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("worldarchive-start-", 0).factory());
    private final CompletableFuture<Void> startWorkStopped = new CompletableFuture<>();
    private final SystemGitCommandRunner gitCommands = new SystemGitCommandRunner();
    private final Clock clock;
    private final ConfigurationGate gate;

    private volatile RuntimeState current;

    private final List<RuntimeState> open = new ArrayList<>();
    private boolean closed;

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
        this.catalogLock = new LockedFile(root.resolve("catalog.json"));
        this.inventories = new FileWorldInventoryStore(root.resolve("inventories"));
        this.importSources = new FileImportSourceRegistry(root.resolve("import-sources.json"));
        this.deletions = new FileBackupDeletionRegistry(root.resolve("deleted-backups.txt"));
        this.history = new FileStorageHistoryStore(root.resolve("storage-history"));
        // The last permit may be released on the render thread, and closing a state deletes files, so a worker does
        // it.
        this.gate = new ConfigurationGate(() -> AsyncTasks.run(executor, this::closeRetiredStates));
    }

    public Optional<RuntimeState> current() {
        return Optional.ofNullable(current);
    }

    public synchronized Optional<RuntimeState> install(WorldArchiveConfig config) {
        if (closed) {
            throw new IllegalStateException("WorldArchive is shutting down");
        }
        WorldArchiveConfig resolved = defaults.resolve(config);
        if (current != null && current.config().equals(resolved)) {
            return Optional.empty();
        }
        RuntimeState state = build(resolved, executor);
        current = state;
        open.add(state);
        return Optional.of(state);
    }

    public CompletionStage<Void> prime(Optional<RuntimeState> previous, RuntimeState state) {
        CompletableFuture<Void> tools = previous
                .filter(before -> before.config().git().equals(state.config().git()))
                .flatMap(before -> before.selector().gitCheck())
                .map(checked -> {
                    state.selector().gitCheck(checked);
                    return CompletableFuture.<Void>completedFuture(null);
                })
                .orElseGet(() -> checkGitTools(state).toCompletableFuture());
        if (previous.filter(before -> before.storagePaths().equals(state.storagePaths())).isPresent()) {
            return tools;
        }
        ConfigurationGate.Permit permit = gate.enterSettingsWork();
        FileBackupImportService stoppable = build(state.config(), startWork).imports();
        CompletableFuture<Void> scan = stoppable.rebuildLocal().handle((summary, failure) -> {
            if (startWork.isShutdown()) {
                LOGGER.info("The game closed while WorldArchive listed the backups in its folders;"
                        + " the next start lists them again");
            } else if (failure != null) {
                LOGGER.warn("WorldArchive could not list the backups in its folders: {}",
                        SafeText.from(failure, "the folders could not be read", MESSAGE_LIMIT));
            } else if (summary.conflicts() > 0 || summary.issues() > 0) {
                LOGGER.warn("WorldArchive listed the backups in its folders with problems: {}", summary.message());
            }
            return (Void) null;
        }).toCompletableFuture();
        CompletableFuture.anyOf(scan, startWorkStopped).whenComplete((ignored, failure) -> permit.close());
        return CompletableFuture.allOf(tools, scan);
    }

    /** Removes the world copies that ended games left behind, and returns the exit backups that they cut off. */
    public CompletionStage<List<ExitRecord>> removeAbandonedCaptures() {
        return AsyncTasks.supply(startWork, () -> {
            try {
                return captures.removeAbandonedCaptures();
            } catch (IOException failure) {
                LOGGER.warn("Old world copies could not be removed: {}", SafeText.from(failure, "no reason", 300));
                return List.of();
            }
        });
    }

    /** For a quit: ends a wait for the player's sign-in, and the scan and cleanup that the next start does again. */
    public void stopForQuit() {
        gitCommands.endSignIns();
        AsyncTasks.run(executor, () -> {
            try {
                // The lock keeps the interrupt out of a repair, which moves the list aside and then writes it again.
                catalogLock.withLock(() -> {
                    startWork.shutdownNow();
                    startWorkStopped.complete(null);
                    return null;
                });
            } catch (IOException failure) {
                LOGGER.warn("The scan of the backup folders could not be stopped: {}",
                        SafeText.from(failure, "no reason was given", MESSAGE_LIMIT));
            }
        });
    }

    public CompletionStage<Void> checkGitTools(RuntimeState state) {
        if (!state.config().git().enabled()) {
            state.selector().gitCheck(new RuntimeDestinationSelector.GitCheck(false, Optional.empty()));
            return CompletableFuture.completedFuture(null);
        }
        return state.git().probeTools().handle((health, failure) -> {
            if (failure != null) {
                LOGGER.warn("WorldArchive could not check Git: {}",
                        SafeText.from(failure, "the check failed", MESSAGE_LIMIT));
                state.selector().gitCheck(new RuntimeDestinationSelector.GitCheck(false, Optional.of(
                        "Git backups are off because WorldArchive could not check Git. Restart the game to try again.")));
            } else if (health.available()) {
                state.selector().gitCheck(new RuntimeDestinationSelector.GitCheck(true, Optional.empty()));
            } else {
                LOGGER.warn("Git backups are off. Git: {}. Git LFS: {}",
                        health.gitVersion().or(health::gitFailure).orElseThrow(),
                        health.lfsVersion().or(health::lfsFailure).orElseThrow());
                state.selector().gitCheck(new RuntimeDestinationSelector.GitCheck(
                        false, Optional.of("Git backups are off. " + health.summary())));
            }
            return null;
        });
    }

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
            List<BackupRecord> records = catalog.listAll();
            RuntimeDestinationPathGuard.requireZipFolders(before, after, records);
            if (!before.gitRepository().equals(after.gitRepository())) {
                RuntimeDestinationPathGuard.requireGitFolder(
                        state.get().git(), build(defaults.resolve(config), executor).git(), records);
            }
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

    /** Waits for the workers, because the game exits right after and would cut their cleanup off. */
    public boolean shutdown(boolean workFinished, Duration grace) throws InterruptedException {
        close();
        executor.shutdown();
        if (workFinished && executor.awaitTermination(grace.toNanos(), TimeUnit.NANOSECONDS)) {
            return true;
        }
        startWork.shutdownNow();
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

    private FolderOrigin origin(Path folder) {
        try {
            return defaults.origin(folder);
        } catch (IOException unreadable) {
            return FolderOrigin.CHOSEN;
        }
    }

    private RuntimeState build(WorldArchiveConfig config, ExecutorService workers) {
        RuntimeStoragePaths paths = RuntimeStoragePaths.from(config);
        WorldGitSnapshotStore git = new WorldGitSnapshotStore(
                GitBackendSettings.from(config.git(), origin(paths.gitRepository()), clock),
                config.worlds().stream()
                        .filter(world -> world.remoteUrl().isPresent())
                        .collect(Collectors.toUnmodifiableMap(WorldConfig::worldId, world -> world.remoteUrl().get())),
                gitCommands,
                workers);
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
                        catalog, captures, inventories, selector, captureMutex, operationGate, workers, clock),
                new BackupRecoveryService(
                        catalog, git, zipStores, importSources, deletions, identities, finalizer, workers,
                        operationGate, clock),
                new FileBackupImportService(
                        catalog, importSources, deletions, git, zipStores, () -> configuredWorlds, operationGate,
                        workers, clock),
                new ManagedStorageService(
                        () -> config, catalog, deletions, git, zipStores, history, operationGate, workers, clock,
                        clock.getZone()));
    }
}
