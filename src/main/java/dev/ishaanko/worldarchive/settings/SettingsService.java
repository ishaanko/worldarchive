package dev.ishaanko.worldarchive.settings;

import dev.ishaanko.worldarchive.config.UnreadableConfigurationException;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldArchiveConfigStore;
import dev.ishaanko.worldarchive.config.WorldIdentityStore;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.settings.WorldConfigReconciler.DiscoveredWorld;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// Every change is an update of what the file holds at that moment. All file work, listeners and guards
// run on the executor, which must run one task at a time.
public final class SettingsService {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final int MESSAGE_LIMIT = 512;

    private final WorldArchiveConfigStore store;
    private final Path savesDirectory;
    private final WorldIdentityStore identities;
    private final Executor executor;
    private final Clock clock;
    private final Set<Path> knownWorlds = ConcurrentHashMap.newKeySet();
    private final List<Consumer<WorldArchiveConfig>> listeners = new CopyOnWriteArrayList<>();
    private final List<Function<WorldArchiveConfig, Runnable>> guards = new CopyOnWriteArrayList<>();
    private final AtomicReference<PendingValidation> pendingValidation = new AtomicReference<>();
    private volatile WorldArchiveConfig current = WorldArchiveConfig.defaults();
    private volatile UnreadableConfigurationException unreadable;
    private volatile List<WorldNotice> notices = List.of();

    public SettingsService(
            WorldArchiveConfigStore store,
            Path savesDirectory,
            WorldIdentityStore identities,
            Executor executor,
            Clock clock) {
        this.store = store;
        this.savesDirectory = savesDirectory.toAbsolutePath().normalize();
        this.identities = identities;
        this.executor = executor;
        this.clock = clock;
    }

    // Product defaults, which nothing saves, before the first load and while the file cannot be read.
    public WorldArchiveConfig current() {
        return current;
    }

    public Optional<UnreadableConfigurationException> unreadable() {
        return Optional.ofNullable(unreadable);
    }

    public List<WorldNotice> notices() {
        return notices;
    }

    public void addConfigurationListener(Consumer<WorldArchiveConfig> listener) {
        listeners.add(listener);
    }

    // A guard may refuse a change by throwing; its release runs after the change was published or failed.
    public void addConfigurationGuard(Function<WorldArchiveConfig, Runnable> guard) {
        guards.add(guard);
    }

    public CompletionStage<WorldArchiveConfig> load() {
        return AsyncTasks.supplyChecked(executor, this::loadNow);
    }

    public CompletionStage<WorldArchiveConfig> update(UnaryOperator<WorldArchiveConfig> change) {
        return AsyncTasks.supplyChecked(executor, () -> updateNow(change));
    }

    public CompletionStage<WorldArchiveConfig> saveSettings(UnaryOperator<WorldArchiveConfig> edits) {
        return AsyncTasks.supplyChecked(executor, () -> refresh(edits));
    }

    // The folder counts as a world at once, so no destination can be saved inside it from then on.
    public CompletionStage<WorldArchiveConfig> registerWorld(WorldId worldId, Path worldDirectory) {
        var world = new DiscoveredWorld(worldDirectory, worldId);
        remember(List.of(world.path()));
        return update(config -> config.withWorlds(
                WorldConfigReconciler.reconcile(config.worlds(), List.of(world)).worlds()));
    }

    // A world that already has a remote keeps it, so an import from a USB copy does not redirect uploads.
    public CompletionStage<WorldArchiveConfig> connectWorldRemotes(Map<WorldId, String> connections) {
        Map<WorldId, String> requested = Map.copyOf(connections);
        if (requested.isEmpty()) {
            return CompletableFuture.completedFuture(current);
        }
        return update(config -> config.withWorlds(config.worlds().stream()
                .map(world -> world.remoteUrl().isEmpty() && requested.containsKey(world.worldId())
                        ? world.withRemoteUrl(Optional.of(requested.get(world.worldId())))
                        : world)
                .toList()));
    }

    // Returns where the unreadable file was kept; empty when the file reads again and was only loaded.
    public CompletionStage<Optional<Path>> reset() {
        return AsyncTasks.supplyChecked(executor, this::resetNow);
    }

    // Only the newest waiting draft is checked, and it must not change afterwards: hand in a copy.
    public CompletableFuture<SettingsValidation> validate(SettingsDraft draft) {
        PendingValidation next = new PendingValidation(draft, new CompletableFuture<>());
        PendingValidation replaced = pendingValidation.getAndSet(next);
        if (replaced != null) {
            replaced.result().cancel(false);
        }
        try {
            executor.execute(this::validatePending);
        } catch (RejectedExecutionException exception) {
            pendingValidation.compareAndSet(next, null);
            next.result().completeExceptionally(exception);
        }
        return next.result();
    }

    private void validatePending() {
        PendingValidation pending = pendingValidation.getAndSet(null);
        if (pending == null) {
            return;
        }
        try {
            pending.result().complete(pending.draft().validate(List.copyOf(knownWorlds)));
        } catch (Throwable failure) {
            pending.result().completeExceptionally(failure);
        }
    }

    private WorldArchiveConfig loadNow() throws IOException {
        WorldArchiveConfig loaded;
        try {
            loaded = store.load();
        } catch (UnreadableConfigurationException exception) {
            unreadable = exception;
            throw exception;
        }
        unreadable = null;
        current = loaded;
        try {
            refresh(UnaryOperator.identity());
        } catch (IOException | RuntimeException exception) {
            LOGGER.warn("WorldArchive could not save its list of worlds: {}",
                    SafeText.from(exception, "the list could not be saved", MESSAGE_LIMIT));
        }
        if (current == loaded) {
            // Nothing new was saved or published, but a retried load must still reach the listeners.
            publish(loaded);
        }
        return current;
    }

    private WorldArchiveConfig refresh(UnaryOperator<WorldArchiveConfig> edits) throws IOException {
        requireReadable();
        Scan scan = scan(current);
        List<WorldNotice> reconciled = new ArrayList<>();
        try {
            return updateNow(config -> {
                WorldArchiveConfig edited = edits.apply(config);
                var reconciliation = WorldConfigReconciler.reconcile(edited.worlds(), scan.worlds());
                reconciled.addAll(reconciliation.notices());
                return edited.withWorlds(reconciliation.worlds());
            });
        } finally {
            notices = Stream.concat(scan.notices().stream(), reconciled.stream()).toList();
        }
    }

    private WorldArchiveConfig updateNow(UnaryOperator<WorldArchiveConfig> change) throws IOException {
        requireReadable();
        List<Runnable> releases = new ArrayList<>();
        try {
            WorldArchiveConfig saved = store.update(fresh -> {
                WorldArchiveConfig changed = change.apply(fresh);
                if (!changed.equals(fresh)) {
                    releases.addAll(acquireGuards(changed));
                }
                return changed;
            }, List.copyOf(knownWorlds));
            if (!saved.equals(current)) {
                createNewFolders(current, saved);
                current = saved;
                publish(saved);
            }
            return saved;
        } catch (UnreadableConfigurationException exception) {
            unreadable = exception;
            throw exception;
        } finally {
            release(releases);
        }
    }

    private void requireReadable() throws UnreadableConfigurationException {
        UnreadableConfigurationException failure = unreadable;
        if (failure != null) {
            throw new UnreadableConfigurationException(failure.file(), failure.getCause());
        }
    }

    private Optional<Path> resetNow() throws IOException {
        Scan scan = scan(WorldArchiveConfig.defaults());
        List<WorldNotice> reconciled = new ArrayList<>();
        List<Runnable> releases = new ArrayList<>();
        try {
            Optional<WorldArchiveConfigStore.Reset> reset = store.reset(defaults -> {
                var reconciliation = WorldConfigReconciler.reconcile(List.of(), scan.worlds());
                reconciled.addAll(reconciliation.notices());
                WorldArchiveConfig fresh = defaults.withWorlds(reconciliation.worlds());
                releases.addAll(acquireGuards(fresh));
                return fresh;
            }, List.copyOf(knownWorlds), clock.instant());
            if (reset.isEmpty()) {
                loadNow();
                return Optional.empty();
            }
            unreadable = null;
            current = reset.get().config();
            notices = Stream.concat(scan.notices().stream(), reconciled.stream()).toList();
            publish(reset.get().config());
            return Optional.of(reset.get().keptCopy());
        } finally {
            release(releases);
        }
    }

    private Scan scan(WorldArchiveConfig reference) throws IOException {
        List<Path> folders = WorldFolderDiscovery.discover(savesDirectory);
        remember(folders);
        List<DiscoveredWorld> found = new ArrayList<>(folders.size());
        List<WorldNotice> scanNotices = new ArrayList<>();
        for (Path folder : folders) {
            try {
                found.add(new DiscoveredWorld(folder, identities.loadOrCreate(folder)));
            } catch (IOException exception) {
                scanNotices.add(new WorldNotice.IdentityUnreadable(folder, reason(exception)));
            }
        }
        for (WorldConfigReconciler.Copy copy : WorldConfigReconciler.copies(reference.worlds(), found)) {
            int index = found.indexOf(new DiscoveredWorld(copy.folder(), copy.copiedId()));
            try {
                WorldId own = identities.giveCopyItsOwnIdentity(copy.folder(), copy.copiedId()).worldId();
                found.set(index, new DiscoveredWorld(copy.folder(), own));
                scanNotices.add(new WorldNotice.CopyGotOwnIdentity(copy.folder(), copy.original()));
            } catch (IOException exception) {
                found.remove(index);
                scanNotices.add(new WorldNotice.IdentityUnreadable(copy.folder(), reason(exception)));
            }
        }
        return new Scan(found, scanNotices);
    }

    // Backups never create a chosen folder (a missing one means its drive is away), so naming it here does.
    private static void createNewFolders(WorldArchiveConfig before, WorldArchiveConfig after) {
        Set<Path> added = new LinkedHashSet<>(after.destinations());
        added.removeAll(before.destinations());
        for (Path folder : added) {
            try {
                Files.createDirectories(folder);
            } catch (IOException | SecurityException failure) {
                LOGGER.warn("WorldArchive could not create the backup folder {}: {}", folder,
                        SafeText.from(failure, "no reason was given", MESSAGE_LIMIT));
            }
        }
    }

    private void remember(Collection<Path> worldFolders) {
        worldFolders.forEach(folder -> knownWorlds.add(folder.toAbsolutePath().normalize()));
    }

    private List<Runnable> acquireGuards(WorldArchiveConfig config) {
        List<Runnable> releases = new ArrayList<>(guards.size());
        try {
            for (Function<WorldArchiveConfig, Runnable> guard : guards) {
                releases.add(guard.apply(config));
            }
            return releases;
        } catch (RuntimeException | Error exception) {
            release(releases);
            throw exception;
        }
    }

    private static void release(List<Runnable> releases) {
        for (int index = releases.size() - 1; index >= 0; index--) {
            releases.get(index).run();
        }
    }

    private void publish(WorldArchiveConfig config) {
        for (Consumer<WorldArchiveConfig> listener : listeners) {
            try {
                listener.accept(config);
            } catch (RuntimeException exception) {
                LOGGER.warn("WorldArchive configuration listener failed: {}",
                        SafeText.from(exception, "Configuration listener failed", MESSAGE_LIMIT));
            }
        }
    }

    private static String reason(IOException exception) {
        return SafeText.from(exception, "the identity file could not be read", MESSAGE_LIMIT);
    }

    private record Scan(List<DiscoveredWorld> worlds, List<WorldNotice> notices) {
    }

    private record PendingValidation(SettingsDraft draft, CompletableFuture<SettingsValidation> result) {
    }
}
