package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.core.CreateBackupRequest;
import dev.ishaanko.worldarchive.core.DamagedCopyException;
import dev.ishaanko.worldarchive.core.ExitRecord;
import dev.ishaanko.worldarchive.core.FileSystemBackupCaptureFactory.CopyMark;
import dev.ishaanko.worldarchive.core.WorldSaver;
import dev.ishaanko.worldarchive.core.WorldTree;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.BackupWorldSelection;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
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
    // A world that opens waits this long for a backup that still copies it. Then a copy of the closed world fails.
    private static final Duration START_WAIT = Duration.ofMinutes(2);
    private static final int NO_TICK = -1;
    private static final String CLOSED_UNSAVED = "The world closed before the backup could save it";
    private final ServiceGraph graph;
    private final WorldIdentityResolver resolver;
    private final BackgroundReports reports;
    private final LongSupplier nanoTime;
    // Guards session, closed and the mutable fields of Session. Nothing is completed or reported under it.
    private final Object lock = new Object();
    private final Map<WorldId, Notice> warnings = new ConcurrentHashMap<>();
    private final AtomicInteger exitBackups = new AtomicInteger();
    private final Queue<ExitRecord> unfinished = new ConcurrentLinkedQueue<>();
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
        Runnable stale;
        synchronized (lock) {
            // A server that failed while it stopped never reported it, and must not be asked for another save.
            stale = stopWaiting("The previous world closed before its backup could start");
            session = null;
        }
        stale.run();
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
        OpenBackup unsaved;
        synchronized (lock) {
            if (session == null || !session.server.equals(server)) {
                return;
            }
            session.stopping = true;
            unsaved = session.awaiting;
            session.exitWanted = !closed && state
                    .map(current -> TriggerCheck.anyDestinationTakes(current.config(), BackupTrigger.WORLD_EXIT))
                    .orElse(true);
        }
        if (unsaved != null) {
            unsaved.failUnsaved();
        }
    }

    public void saved(LiveServer server, boolean flush, boolean force) {
        synchronized (lock) {
            if (session != null && session.server.equals(server) && session.stopping && flush && !force) {
                session.finalSaveDone = true;
            }
        }
    }

    public void stopped(LiveServer server) {
        Session ended;
        boolean exitWanted;
        CompletableFuture<Optional<WorldTree>> nextSave;
        synchronized (lock) {
            if (session == null || !session.server.equals(server)) {
                return;
            }
            ended = session;
            exitWanted = ended.exitWanted;
            ended.closedAfterSave = ended.finalSaveDone;
            nextSave = ended.nextSave;
            session = null;
        }
        if (nextSave != null) {
            answerWithoutServer(ended, nextSave);
        }
        if (exitWanted && ended.closedAfterSave) {
            startExitBackup(ended);
        } else if (exitWanted) {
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

    public int exitBackupsRunning() {
        return exitBackups.get();
    }

    /** The exit backups that earlier games did not finish. Call it before the player can delete a backup. */
    public void addUnfinished(List<ExitRecord> exits) {
        for (ExitRecord exit : exits) {
            markIfListed(exit);
            unfinished.add(exit);
        }
    }

    /** Call it when the backup list is up to date and Git is checked; what settings hold up now waits for a next call. */
    public void finishUnfinished() {
        synchronized (lock) {
            if (closed) {
                return;
            }
        }
        for (ExitRecord next = unfinished.poll(); next != null; next = unfinished.poll()) {
            ExitRecord exit = next;
            ConfigurationGate.Permit permit;
            try {
                permit = graph.gate().enterWork();
            } catch (IllegalStateException settingsBeingSaved) {
                unfinished.add(exit);
                return;
            }
            AsyncTasks.supplyChecked(graph.executor(), () -> finish(exit, permit)).whenComplete((started, failure) -> {
                if (failure != null && !graph.executor().isShutdown()) {
                    reports.exitNotMade(BackgroundNotices.finishLater(BackgroundNotices.exitOutcome(null, failure)));
                }
                if (failure != null || !started) {
                    permit.close();
                }
            });
        }
    }

    private boolean finish(ExitRecord exit, ConfigurationGate.Permit permit) throws IOException {
        Optional<RuntimeState> current = graph.current();
        if (current.isEmpty()) {
            return false;
        }
        // The scan of the backup folders may have listed what a destination finished before the game ended.
        markIfListed(exit);
        if (current.get().coordinator().deletedByPlayer(exit)) {
            discard(exit);
            return false;
        }
        Optional<BackupCapture> copy = Optional.empty();
        if (exit.mayTryAgain()) {
            exit.countTry();
            copy = exit.read();
        }
        if (copy.isEmpty()) {
            discard(exit);
            reports.exitNotMade(lost(exit));
            return false;
        }
        RuntimeState state = current.get();
        BackupManifest manifest = copy.get().manifest();
        WorldId worldId = manifest.worldId();
        // The world itself is never read here, so it may be gone. The settings only check its folder when they list it.
        Path world = state.config().world(worldId).map(WorldConfig::path).orElse(copy.get().worldDirectory());
        CreateBackupRequest request = new CreateBackupRequest(
                worldId, world, manifest.worldName(), manifest.label(), manifest.trigger());
        if (TriggerCheck.evaluate(state, resolver.storageIssue(), request)
                instanceof TriggerCheck.Decision.Refused refused) {
            if (!exit.mayTryAgain()) {
                discard(exit);
            }
            reports.exitNotMade(finishOutcome(exit, manifest, null, new IllegalStateException(refused.message())));
            return false;
        }
        CompletableFuture<Void> cancel = new CompletableFuture<>();
        BackgroundReports.ExitReport report = reports.exitStarted(
                BackgroundNotices.finishStarted(manifest.worldName()), () -> cancel.complete(null));
        CompletableFuture<BackupResult> finished = state.coordinator().finishExitBackup(
                request, exit, copy.get(), report);
        finished.whenComplete((result, failure) ->
                        ended(worldId, report, finishOutcome(exit, manifest, result, failure)))
                .whenComplete((result, failure) -> state.releaseWhenIdle(permit, worldId));
        cancel.thenRun(() -> finished.cancel(true));
        return true;
    }

    private Notice finishOutcome(ExitRecord exit, BackupManifest manifest, BackupResult result, Throwable failure) {
        if (failure instanceof DamagedCopyException) {
            return lost(exit);
        }
        Notice outcome = BackgroundNotices.exitOutcome(result, failure);
        return switch (outcome.severity()) {
            case SUCCESS -> BackgroundNotices.finishDone(manifest.worldName());
            case WARNING -> outcome;
            case ERROR -> exit.mayTryAgain()
                    ? BackgroundNotices.finishLater(outcome)
                    : listedOutcome(exit).orElse(outcome);
        };
    }

    /** Without its private copy, only what a destination finished before the game ended is left of the backup. */
    private Notice lost(ExitRecord exit) {
        return listedOutcome(exit).orElseGet(BackgroundNotices::exitInterrupted);
    }

    private Optional<Notice> listedOutcome(ExitRecord exit) {
        try {
            return graph.catalog().find(exit.backupId()).map(record -> record.result().status() == BackupStatus.SUCCESS
                    ? BackgroundNotices.finishDone(record.manifest().worldName())
                    : BackgroundNotices.exitOutcome(record.result(), null));
        } catch (IOException unreadable) {
            return Optional.empty();
        }
    }

    private void markIfListed(ExitRecord exit) {
        try {
            if (graph.catalog().find(exit.backupId()).isPresent()) {
                exit.markListed();
            }
        } catch (IOException failure) {
            LOGGER.warn("An unfinished exit backup could not be compared with the backup list: {}", failure.toString());
        }
    }

    private static void discard(ExitRecord exit) {
        try {
            exit.discard();
        } catch (IOException inUse) {
            LOGGER.warn("The world copy of an exit backup could not be removed: {}", inUse.toString());
        }
    }

    private void ended(WorldId worldId, BackgroundReports.ExitReport report, Notice outcome) {
        report.finished(outcome);
        if (outcome.severity() == Notice.Severity.SUCCESS) {
            warnings.remove(worldId);
        } else {
            warnings.put(worldId, outcome);
        }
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
        backup.saveNow(backup.firstSave);
        server.setAutoSave(false);
        CopyMark copying = graph.captures().markCopying(current.realWorld);
        backup.follow(backup.state.coordinator().createBackup(
                backup.request, backup::awaitSave, copying, () -> resumeSaving(current), backup.listener));
    }

    /** After the final save nothing writes the world, so the backup can go on and copy it as a closed one. */
    private static void answerWithoutServer(Session ended, CompletableFuture<Optional<WorldTree>> save) {
        if (ended.closedAfterSave) {
            save.complete(Optional.empty());
        } else {
            save.completeExceptionally(new IllegalStateException(CLOSED_UNSAVED));
        }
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
        CopyMark copying = graph.captures().markCopying(ended.selection.worldDirectory());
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

    private boolean runExitBackup(Session ended, ConfigurationGate.Permit permit, CopyMark copying)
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
                BackgroundReports.ExitReport report = reports.exitStarted(
                        BackgroundNotices.exitStarted(), () -> cancel.complete(null));
                CompletableFuture<BackupResult> backup = state.coordinator()
                        .createBackup(proceed.request(), WorldSaver.CLOSED_WORLD, copying, () -> { }, report);
                // Chained, so the outcome is reported before the permit that quitting waits for is released.
                backup.whenComplete((result, failure) -> {
                    exitBackups.decrementAndGet();
                    ended(worldId, report, BackgroundNotices.exitOutcome(result, failure));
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
        CompletableFuture<Optional<WorldTree>> nextSave = session.nextSave;
        boolean exitAwaited = session.exitWanted;
        session.awaiting = null;
        session.nextSave = null;
        session.exitWanted = false;
        return () -> {
            if (requested != null) {
                requested.completeExceptionally(new IllegalStateException(reason));
            }
            if (nextSave != null) {
                nextSave.completeExceptionally(new IllegalStateException(reason));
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
        // A copy that saw a change waits for this save; the server thread, or the end of the server, answers it.
        private CompletableFuture<Optional<WorldTree>> nextSave;
        private boolean exitWanted;
        private boolean finalSaveDone;
        private boolean closedAfterSave;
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
        private CompletableFuture<Optional<WorldTree>> firstSave = new CompletableFuture<>();
        private volatile int savedAt;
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

        private void follow(CompletableFuture<BackupResult> backup) {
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
                if (result.hasCopy()) {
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

        /** Server thread only, so nothing writes the world between the save and the look at its files. */
        private void saveNow(CompletableFuture<Optional<WorldTree>> save) {
            savedAt = session.server.tickCount();
            try {
                session.server.saveAll();
                save.complete(Optional.of(WorldTree.afterSave(session.realWorld)));
            } catch (RuntimeException failure) {
                LOGGER.warn("The world could not be saved for a backup: {}", SafeText.from(failure, "no reason", 300));
                save.completeExceptionally(new IllegalStateException(
                        "The world could not be saved, so no backup was made. " + SafeText.from(failure, "", 300)));
            } catch (IOException failure) {
                save.completeExceptionally(failure);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                save.completeExceptionally(new IllegalStateException(CLOSED_UNSAVED));
            }
        }

        private Optional<WorldTree> awaitSave() throws IOException, InterruptedException {
            CompletableFuture<Optional<WorldTree>> save = firstSave == null ? requestSave() : firstSave;
            firstSave = null;
            try {
                return save.get();
            } catch (ExecutionException failure) {
                switch (failure.getCause()) {
                    case IOException exception -> throw exception;
                    case RuntimeException exception -> throw exception;
                    default -> throw new IOException(failure.getCause());
                }
            } finally {
                synchronized (lock) {
                    session.nextSave = null;
                }
            }
        }

        private CompletableFuture<Optional<WorldTree>> requestSave() {
            CompletableFuture<Optional<WorldTree>> save = new CompletableFuture<>();
            boolean open;
            synchronized (lock) {
                open = LiveWorldBackups.this.session == session && !closed;
                session.nextSave = open ? save : null;
            }
            if (!open) {
                answerWithoutServer(session, save);
                return save;
            }
            try {
                session.server.execute(() -> saveAgain(save));
            } catch (RejectedExecutionException closing) {
                LOGGER.debug("The server is closing; the backup goes on when it has stopped");
            }
            return save;
        }

        private void saveAgain(CompletableFuture<Optional<WorldTree>> save) {
            boolean wanted;
            synchronized (lock) {
                // A stopping server makes its own final save, and stopped() answers after that.
                wanted = session.nextSave == save && !session.stopping;
            }
            if (wanted && session.server.isServerThread()) {
                saveNow(save);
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
            completeExceptionally(new IllegalStateException(CLOSED_UNSAVED));
        }
    }
}
