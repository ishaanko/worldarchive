package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.core.CaptureKind;
import dev.ishaanko.worldarchive.core.CreateBackupRequest;
import dev.ishaanko.worldarchive.core.WorldOperationGate;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.BackupWorldSelection;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// Server events arrive on the server thread; every handler but starting returns at once.
public final class LiveWorldBackups {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final long FIRST_RETRY_NANOS = Duration.ofMillis(250).toNanos();
    private static final long LAST_RETRY_NANOS = Duration.ofSeconds(30).toNanos();
    private static final int NAME_LIMIT = 120;
    // A world that opens waits this long for a backup that still copies it; after that the copy sees writes and fails.
    private static final Duration START_WAIT = Duration.ofMinutes(2);
    private static final int NO_TICK = -1;
    private final ServiceGraph graph;
    private final WorldIdentityResolver resolver;
    private final BackgroundReports reports;
    private final LongSupplier nanoTime;
    // Guards session, closed and the mutable fields of Session. Nothing is completed or reported under it.
    private final Object lock = new Object();
    private final Map<WorldId, Notice> warnings = new ConcurrentHashMap<>();
    private final AtomicInteger exitBackups = new AtomicInteger();
    private Session session;
    private boolean closed;

    public LiveWorldBackups(
            ServiceGraph graph, WorldIdentityResolver resolver, BackgroundReports reports, LongSupplier nanoTime) {
        this.graph = graph;
        this.resolver = resolver;
        this.reports = reports;
        this.nanoTime = nanoTime;
    }

    public enum OpenWorld {
        NOT_OPEN,
        LOADING,
        READY
    }

    // Loading writes the world, so wait while a world-exit backup still copies it. The game shows its loading screen.
    public void starting(LiveServer server) {
        Path world = server.worldDirectory();
        try {
            if (!graph.captures().awaitNotCopying(world, START_WAIT)) {
                LOGGER.warn("The world opens while a backup still copies it; that backup will likely fail");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public void started(LiveServer server) {
        BackupWorldSelection selection = selection(server);
        if (!resolver.inSaves(selection)) {
            return;
        }
        Path world = realPath(selection.worldDirectory());
        Runnable stale;
        synchronized (lock) {
            if (closed) {
                return;
            }
            stale = stopWaiting("The previous world closed before its backup could start");
            session = new Session(server, selection, world, nanoTime.getAsLong());
        }
        stale.run();
        resolve();
    }

    public void stopping(LiveServer server) {
        Optional<RuntimeState> state = graph.current();
        Runnable displaced;
        synchronized (lock) {
            if (session == null || !session.server.equals(server)) {
                return;
            }
            session.stopping = true;
            displaced = stopWaiting("The world closed before the backup could save it");
            boolean wanted = !closed && state
                    .map(current -> TriggerCheck.anyDestinationTakes(current.config(), BackupTrigger.WORLD_EXIT))
                    .orElse(true);
            session.exitSave = wanted ? ExitSave.AWAITED : ExitSave.NONE;
        }
        displaced.run();
    }

    public void saved(LiveServer server, boolean flush, boolean force) {
        synchronized (lock) {
            if (session != null && session.server.equals(server) && session.exitSave == ExitSave.AWAITED
                    && flush && !force) {
                session.exitSave = ExitSave.DONE;
            }
        }
    }

    public void stopped(LiveServer server) {
        Session ended;
        ExitSave exitSave;
        synchronized (lock) {
            if (session == null || !session.server.equals(server)) {
                return;
            }
            ended = session;
            exitSave = ended.exitSave;
            ended.exitSave = ExitSave.NONE;
            session = null;
        }
        if (exitSave == ExitSave.DONE) {
            startExitBackup(ended);
        } else if (exitSave == ExitSave.AWAITED) {
            reports.exitNotMade(BackgroundNotices.saveMissing());
        }
    }

    public void abandon(LiveServer server, Throwable failure) {
        Runnable taken;
        synchronized (lock) {
            if (session == null || !session.server.equals(server)) {
                return;
            }
            taken = stopWaiting("WorldArchive failed while the world changed state: "
                    + SafeText.from(failure, "no reason was given", 200));
        }
        taken.run();
    }

    public void tick() {
        resolve();
        graph.current().ifPresent(this::startScheduledBackup);
    }

    public void reconcile() {
        synchronized (lock) {
            Session current = session;
            if (current == null) {
                return;
            }
            current.generation++;
            current.resolving = false;
            current.refused = false;
            current.retryDelay = FIRST_RETRY_NANOS;
            current.nextAttempt = nanoTime.getAsLong();
            if (current.world != null
                    && !resolver.isRegistered(current.world.worldId(), current.world.worldDirectory())) {
                current.world = null;
            }
        }
    }

    public void close() {
        Runnable taken;
        synchronized (lock) {
            closed = true;
            taken = stopWaiting("Minecraft is closing");
        }
        taken.run();
    }

    public Optional<BackupWorldContext> liveWorld() {
        synchronized (lock) {
            return session == null || session.stopping ? Optional.empty() : Optional.ofNullable(session.world);
        }
    }

    public OpenWorld openWorld(BackupWorldContext world) {
        synchronized (lock) {
            if (session == null || !session.realWorld.equals(world.worldDirectory())) {
                return OpenWorld.NOT_OPEN;
            }
            return session.world != null && !session.stopping && session.world.worldId().equals(world.worldId())
                    ? OpenWorld.READY
                    : OpenWorld.LOADING;
        }
    }

    public boolean hasPending(WorldId worldId) {
        synchronized (lock) {
            return session != null && session.awaiting != null && session.awaiting.request.worldId().equals(worldId);
        }
    }

    public Optional<Notice> warning(WorldId worldId) {
        return Optional.ofNullable(warnings.get(worldId));
    }

    public boolean exitBackupsRunning() {
        return exitBackups.get() > 0;
    }

    public CompletableFuture<BackupResult> backUpOpenWorld(
            RuntimeState state,
            CreateBackupRequest request,
            ProgressListener listener,
            ConfigurationGate.Permit permit) {
        OpenBackup backup = null;
        String refusal;
        synchronized (lock) {
            refusal = requestRefusal(request.worldId());
            if (refusal == null) {
                backup = new OpenBackup(session, state, request, listener);
                session.awaiting = backup;
            }
        }
        if (refusal != null) {
            permit.close();
            return CompletableFuture.failedFuture(new IllegalStateException(refusal));
        }
        OpenBackup requested = backup;
        requested.whenComplete((result, failure) -> state.releaseWhenIdle(permit, request.worldId()));
        try {
            requested.session.server.execute(() -> saveAndCapture(requested));
        } catch (RejectedExecutionException closing) {
            requested.failUnsaved();
        }
        return requested;
    }

    private String requestRefusal(WorldId worldId) {
        if (closed || session == null || session.stopping || session.world == null
                || !session.world.worldId().equals(worldId)) {
            return "The world is closing. Try again from the world list.";
        }
        if (session.autoSaveBefore != null) {
            return "A backup is still copying this world. Try again in a moment.";
        }
        if (session.awaiting != null) {
            return "Another backup of this world is starting. Try again in a moment.";
        }
        return null;
    }

    private void saveAndCapture(OpenBackup backup) {
        Session current = backup.session;
        LiveServer server = current.server;
        if (!server.isServerThread()) {
            // A stopped server runs a task at once on the caller's thread; never save the world from there.
            backup.failUnsaved();
            return;
        }
        boolean autoSave = server.isAutoSave();
        synchronized (lock) {
            if (current.awaiting != backup) {
                return;
            }
            current.awaiting = null;
            current.autoSaveBefore = autoSave;
        }
        int savedAt = server.tickCount();
        try {
            server.saveAll();
        } catch (RuntimeException failure) {
            resumeSaving(current);
            LOGGER.warn("The world could not be saved for a backup: {}", SafeText.from(failure, "no reason", 300));
            backup.completeExceptionally(new IllegalStateException(
                    "The world could not be saved, so no backup was made. " + SafeText.from(failure, "", 300)));
            return;
        }
        server.setAutoSave(false);
        backup.follow(backup.state.coordinator().createBackup(
                backup.request, CaptureKind.OPEN_WORLD, () -> resumeSaving(current), backup.listener), savedAt);
    }

    private void startScheduledBackup(RuntimeState state) {
        BackupWorldContext world;
        synchronized (lock) {
            world = dueScheduledWorld(state);
        }
        if (world == null || graph.busy(world.worldId())) {
            return;
        }
        WorldId worldId = world.worldId();
        CreateBackupRequest request;
        switch (TriggerCheck.evaluate(state, resolver.storageIssue(), world,
                BackupTrigger.SCHEDULED, Optional.empty())) {
            case TriggerCheck.Decision.Proceed proceed -> request = proceed.request();
            case TriggerCheck.Decision.Refused refused -> {
                if (!refused.reason().silentFor(BackupTrigger.SCHEDULED)) {
                    warn(worldId, BackgroundNotices.scheduledNotMade(refused.message()));
                }
                return;
            }
        }
        ConfigurationGate.Permit permit;
        try {
            permit = graph.gate().enterWork();
        } catch (IllegalStateException settingsBeingSaved) {
            return;
        }
        backUpOpenWorld(state, request, ProgressListener.NO_OP, permit).whenComplete((result, failure) -> {
            Optional<Notice> warning = BackgroundNotices.scheduledOutcome(result, failure);
            if (warning.isPresent()) {
                warn(worldId, warning.get());
            } else if (failure == null) {
                warnings.remove(worldId);
            }
        });
    }

    private BackupWorldContext dueScheduledWorld(RuntimeState state) {
        Session current = session;
        if (closed || current == null || current.world == null || current.stopping) {
            return null;
        }
        if (!state.config().triggers().scheduledEnabled()) {
            current.scheduleInterval = 0;
            return null;
        }
        long interval = TimeUnit.MINUTES.toNanos(state.config().triggers().scheduleIntervalMinutes());
        long now = nanoTime.getAsLong();
        if (current.scheduleInterval != interval) {
            current.scheduleInterval = interval;
            current.nextScheduled = now + interval;
            return null;
        }
        if (now - current.nextScheduled < 0) {
            return null;
        }
        current.nextScheduled = now + interval;
        if (current.awaiting != null || current.autoSaveBefore != null
                || current.lastBackupTick == current.server.tickCount()) {
            return null;
        }
        return current.world;
    }

    private void startExitBackup(Session ended) {
        ConfigurationGate.Permit permit;
        try {
            permit = graph.gate().enterWork();
        } catch (IllegalStateException refused) {
            reports.exitNotMade(BackgroundNotices.exitNotMade(refused.getMessage()));
            return;
        }
        exitBackups.incrementAndGet();
        // Marked from here on, so a server that opens the world again waits even before the copy starts.
        WorldOperationGate.Permit copying = graph.captures().markCopying(ended.selection.worldDirectory());
        try {
            graph.executor().execute(() -> {
                boolean started = false;
                try {
                    started = runExitBackup(ended, permit, copying);
                } catch (IOException | RuntimeException failure) {
                    reports.exitNotMade(BackgroundNotices.exitNotMade(SafeText.from(
                            failure, "WorldArchive could not read the world's identity", 200)));
                } finally {
                    if (!started) {
                        copying.close();
                        permit.close();
                        exitBackups.decrementAndGet();
                    }
                }
            });
        } catch (RejectedExecutionException shuttingDown) {
            copying.close();
            permit.close();
            exitBackups.decrementAndGet();
            reports.exitNotMade(BackgroundNotices.exitNotMade("WorldArchive is shutting down"));
        }
    }

    private boolean runExitBackup(Session ended, ConfigurationGate.Permit permit, WorldOperationGate.Permit copying)
            throws IOException {
        BackupWorldContext world = ended.world;
        if (world == null) {
            switch (resolver.resolve(ended.selection)) {
                case WorldIdentityResolver.Resolution.Resolved resolved -> world = resolved.world();
                case WorldIdentityResolver.Resolution.Refused refused -> {
                    reports.exitNotMade(BackgroundNotices.exitNotMade(refused.reason()));
                    return false;
                }
            }
        }
        Optional<RuntimeState> current = graph.current();
        if (current.isEmpty()) {
            reports.exitNotMade(BackgroundNotices.exitNotMade(
                    "WorldArchive settings could not be loaded. Open WorldArchive settings to see why"));
            return false;
        }
        RuntimeState state = current.get();
        switch (TriggerCheck.evaluate(state, resolver.storageIssue(), world,
                BackupTrigger.WORLD_EXIT, Optional.empty())) {
            case TriggerCheck.Decision.Proceed proceed -> {
                WorldId worldId = world.worldId();
                CompletableFuture<Void> cancel = new CompletableFuture<>();
                BackgroundReports.ExitReport report = reports.exitStarted(() -> cancel.complete(null));
                CompletableFuture<BackupResult> backup = state.coordinator()
                        .createBackup(proceed.request(), CaptureKind.CLOSED_WORLD, copying::close, report);
                // Chained, so the outcome is reported before the permit that quitting waits for is released.
                backup.whenComplete((result, failure) -> {
                    exitBackups.decrementAndGet();
                    Notice outcome = BackgroundNotices.exitOutcome(result, failure);
                    report.finished(outcome);
                    if (outcome.severity() == Notice.Severity.SUCCESS) {
                        warnings.remove(worldId);
                    } else {
                        warnings.put(worldId, outcome);
                    }
                }).whenComplete((result, failure) -> state.releaseWhenIdle(permit, worldId));
                cancel.thenRun(() -> backup.cancel(true));
                return true;
            }
            case TriggerCheck.Decision.Refused refused -> {
                if (!refused.reason().silentFor(BackupTrigger.WORLD_EXIT)) {
                    reports.exitNotMade(BackgroundNotices.exitNotMade(refused.message()));
                }
                return false;
            }
        }
    }

    // The session stays paused until autosave is back, so another backup never takes the pause for the player's own.
    private void resumeSaving(Session paused) {
        try {
            paused.server.execute(() -> restoreAutoSave(paused));
        } catch (RejectedExecutionException stopped) {
            synchronized (lock) {
                paused.autoSaveBefore = null;
            }
            LOGGER.debug("The server stopped before autosave could be restored");
        }
    }

    private void restoreAutoSave(Session paused) {
        Boolean before;
        boolean running;
        synchronized (lock) {
            before = paused.autoSaveBefore;
            paused.autoSaveBefore = null;
            running = session == paused && !paused.stopping;
        }
        // A stopping server turns saving on for its final save by itself; never touch it then.
        if (before != null && running && paused.server.isServerThread()) {
            paused.server.setAutoSave(before);
        }
    }

    private void warn(WorldId worldId, Notice notice) {
        warnings.put(worldId, notice);
        reports.scheduledWarning(notice);
    }

    private void resolve() {
        Session current;
        long generation;
        synchronized (lock) {
            current = session;
            if (closed || current == null || current.world != null || current.resolving || current.refused
                    || nanoTime.getAsLong() - current.nextAttempt < 0) {
                return;
            }
            current.resolving = true;
            generation = current.generation;
        }
        try {
            graph.executor().execute(() -> resolved(current, generation));
        } catch (RejectedExecutionException shuttingDown) {
            synchronized (lock) {
                current.resolving = false;
            }
        }
    }

    private void resolved(Session resolving, long generation) {
        WorldIdentityResolver.Resolution resolution = null;
        Exception failure = null;
        try {
            resolution = resolver.resolve(resolving.selection);
        } catch (IOException | RuntimeException exception) {
            failure = exception;
        }
        String log = null;
        synchronized (lock) {
            if (session != resolving || resolving.generation != generation) {
                return;
            }
            resolving.resolving = false;
            if (resolution instanceof WorldIdentityResolver.Resolution.Resolved resolved) {
                resolving.world = resolved.world();
            } else if (resolution instanceof WorldIdentityResolver.Resolution.Refused refused) {
                resolving.refused = true;
                log = refused.reason();
            } else {
                resolving.nextAttempt = nanoTime.getAsLong() + resolving.retryDelay;
                resolving.retryDelay = Math.min(resolving.retryDelay * 2, LAST_RETRY_NANOS);
                if (!resolving.failureLogged) {
                    resolving.failureLogged = true;
                    log = SafeText.from(failure, "the identity could not be read", 300) + "; trying again";
                }
            }
        }
        if (log != null) {
            LOGGER.warn("WorldArchive does not back up the open world yet: {}", log);
        }
    }

    private Runnable stopWaiting(String reason) {
        if (session == null) {
            return () -> { };
        }
        OpenBackup requested = session.awaiting;
        boolean exitAwaited = session.exitSave != ExitSave.NONE;
        session.awaiting = null;
        session.exitSave = ExitSave.NONE;
        return () -> {
            if (requested != null) {
                requested.completeExceptionally(new IllegalStateException(reason));
            }
            if (exitAwaited) {
                reports.exitNotMade(BackgroundNotices.saveMissing());
            }
        };
    }

    private static BackupWorldSelection selection(LiveServer server) {
        Path world = server.worldDirectory().toAbsolutePath().normalize();
        Path saves = world.getParent();
        Path folder = world.getFileName();
        if (saves == null || folder == null) {
            throw new IllegalStateException("The open world has no saves folder");
        }
        String levelName = server.levelName() == null ? "" : SafeText.clean(server.levelName(), NAME_LIMIT);
        return new BackupWorldSelection(
                world, saves, folder.toString(), levelName.isEmpty() ? folder.toString() : levelName);
    }

    private static Path realPath(Path world) {
        try {
            return world.toRealPath();
        } catch (IOException missing) {
            return world;
        }
    }

    private enum ExitSave {
        NONE,
        AWAITED,
        DONE
    }

    private static final class Session {
        private final LiveServer server;
        private final BackupWorldSelection selection;
        private final Path realWorld;
        private BackupWorldContext world;
        private boolean stopping;
        private boolean resolving;
        private boolean refused;
        private boolean failureLogged;
        private long generation;
        private long nextAttempt;
        private long retryDelay = FIRST_RETRY_NANOS;
        private long scheduleInterval;
        private long nextScheduled;
        private int lastBackupTick = NO_TICK;
        private OpenBackup awaiting;
        private ExitSave exitSave = ExitSave.NONE;
        private Boolean autoSaveBefore;

        private Session(LiveServer server, BackupWorldSelection selection, Path realWorld, long now) {
            this.server = server;
            this.selection = selection;
            this.realWorld = realWorld;
            this.nextAttempt = now;
        }
    }

    private final class OpenBackup extends CompletableFuture<BackupResult> {
        private final Session session;
        private final RuntimeState state;
        private final CreateBackupRequest request;
        private final ProgressListener listener;
        private CompletableFuture<BackupResult> running;
        private boolean cancelRequested;

        private OpenBackup(
                Session session, RuntimeState state, CreateBackupRequest request, ProgressListener listener) {
            this.session = session;
            this.state = state;
            this.request = request;
            this.listener = listener;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            CompletableFuture<BackupResult> current;
            synchronized (this) {
                current = running;
                cancelRequested = true;
            }
            if (current != null) {
                return current.cancel(mayInterruptIfRunning)
                        && (super.cancel(mayInterruptIfRunning) || isCancelled());
            }
            // While the server saves, only follow() may end this: ending it here would release the settings permit early.
            return withdraw() ? super.cancel(mayInterruptIfRunning) : !isDone();
        }

        private void follow(CompletableFuture<BackupResult> backup, int savedAt) {
            boolean cancel;
            synchronized (this) {
                running = backup;
                cancel = cancelRequested;
            }
            backup.whenComplete((result, failure) -> {
                if (failure != null) {
                    completeExceptionally(failure);
                    return;
                }
                if (result.destinations().stream().anyMatch(DestinationResult::isDurable)) {
                    synchronized (lock) {
                        session.lastBackupTick = savedAt;
                    }
                }
                complete(result);
            });
            if (cancel) {
                backup.cancel(true);
            }
        }

        private boolean withdraw() {
            synchronized (lock) {
                if (session.awaiting != this) {
                    return false;
                }
                session.awaiting = null;
                return true;
            }
        }

        private void failUnsaved() {
            withdraw();
            completeExceptionally(new IllegalStateException("The world closed before the backup could save it"));
        }
    }
}
