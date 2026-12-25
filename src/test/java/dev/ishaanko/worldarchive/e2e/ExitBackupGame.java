package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;

import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldIdentityStore;
import dev.ishaanko.worldarchive.core.ExitRecord;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.runtime.BackgroundReports;
import dev.ishaanko.worldarchive.runtime.LiveServer;
import dev.ishaanko.worldarchive.runtime.LiveWorldBackups;
import dev.ishaanko.worldarchive.runtime.Notice;
import dev.ishaanko.worldarchive.runtime.WorldIdentityResolver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** One run of the game that makes or finishes a world exit backup. {@link #main} is a run that a test can kill. */
final class ExitBackupGame implements AutoCloseable, BackgroundReports {
    final Engine engine;
    final LiveWorldBackups live;
    final List<Notice> outcomes = new CopyOnWriteArrayList<>();
    private final CountDownLatch reached = new CountDownLatch(1);
    private volatile OperationPhase holdAt;
    private volatile Runnable cancel;

    ExitBackupGame(Path root, WorldArchiveConfig config, Instant now) {
        engine = new Engine(root, new Engine.TestClock(now), config, SourceCaptureObserver.NONE);
        WorldIdentityResolver resolver = new WorldIdentityResolver(
                engine.saves, engine.identities, new WorldIdentityResolver.Listener() {
                    @Override
                    public void found(WorldId worldId, Path worldDirectory) {
                    }

                    @Override
                    public void copyFound(Path copy) {
                    }
                });
        resolver.configure(engine.graph.current().orElseThrow().config());
        live = new LiveWorldBackups(engine.graph, resolver, this, System::nanoTime);
    }

    /** Arguments: the root folder and the world's name. Leaves the world, and says when the backup is done. */
    public static void main(String[] arguments) throws Exception {
        Path root = Path.of(arguments[0]);
        Path world = root.resolve("saves").resolve(arguments[1]);
        ExitBackupGame game = new ExitBackupGame(root, Engine.defaultConfig(), Instant.now());
        game.leave(new TestWorld(new WorldIdentityStore().loadOrCreate(world), world, arguments[1]));
        System.out.println("left");
        game.awaitIdle();
        System.out.println("done");
        Thread.sleep(Long.MAX_VALUE);
    }

    void leave(TestWorld world) {
        LiveServer server = new ClosingServer(world);
        live.started(server);
        live.stopping(server);
        live.saved(server, true, false);
        live.stopped(server);
    }

    /** Stops the backup when it gets to the phase, until the game is closed or killed. */
    void leaveAndHoldAt(TestWorld world, OperationPhase phase) throws InterruptedException {
        holdAt = phase;
        leave(world);
        awaitHeld(phase);
    }

    void finishAndHoldAt(OperationPhase phase) throws Exception {
        holdAt = phase;
        startUnfinished();
        awaitHeld(phase);
    }

    private void awaitHeld(OperationPhase phase) throws InterruptedException {
        if (!reached.await(Engine.TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
            throw new AssertionError("The backup never got to " + phase + ": " + outcomes);
        }
    }

    void finishUnfinished() throws Exception {
        startUnfinished();
        awaitIdle();
    }

    /** What the runtime does when the game starts. */
    private void startUnfinished() throws Exception {
        List<ExitRecord> exits = await(engine.graph.removeAbandonedCaptures());
        await(engine.graph.prime(Optional.empty(), engine.graph.current().orElseThrow()));
        live.finishUnfinished(exits);
    }

    void cancel() {
        cancel.run();
    }

    void awaitIdle() throws InterruptedException {
        if (!engine.graph.gate().awaitIdle(Engine.TIMEOUT)) {
            throw new AssertionError("The backup did not finish: " + outcomes);
        }
    }

    /** Like a quit that waited long enough: stops the workers, then lets the next run see this one as ended. */
    @Override
    public void close() throws Exception {
        engine.close();
        abandonCaptures(engine.storage.resolve("capture-temp"));
    }

    /** A test JVM keeps its own lock files, so its captures get the name of a game that is gone. */
    static void abandonCaptures(Path captures) throws IOException {
        if (!Files.isDirectory(captures)) {
            return;
        }
        List<Path> owners;
        try (Stream<Path> entries = Files.list(captures)) {
            owners = entries.filter(Files::isDirectory).toList();
        }
        for (Path owner : owners) {
            String ended = UUID.randomUUID().toString();
            Files.move(owner, captures.resolve(ended));
            Files.createFile(captures.resolve(ended + ".lock"));
        }
    }

    @Override
    public ExitReport exitStarted(Runnable cancelBackup) {
        cancel = cancelBackup;
        return new ExitReport() {
            @Override
            public void onProgress(OperationProgress progress) {
                if (progress.phase() == holdAt) {
                    holdAt = null;
                    reached.countDown();
                    try {
                        new CountDownLatch(1).await();
                    } catch (InterruptedException closing) {
                        throw new IllegalStateException(closing);
                    }
                }
            }

            @Override
            public void finished(Notice notice) {
                outcomes.add(notice);
            }
        };
    }

    @Override
    public void exitNotMade(Notice notice) {
        outcomes.add(notice);
    }

    @Override
    public void scheduledWarning(Notice notice) {
        outcomes.add(notice);
    }

    private record ClosingServer(TestWorld world) implements LiveServer {
        @Override
        public Path worldDirectory() {
            return world.path();
        }

        @Override
        public String levelName() {
            return world.name();
        }

        @Override
        public void execute(Runnable task) {
        }

        @Override
        public boolean isServerThread() {
            return false;
        }

        @Override
        public void saveAll() {
        }

        @Override
        public boolean isAutoSave() {
            return true;
        }

        @Override
        public void setAutoSave(boolean enabled) {
        }

        @Override
        public int tickCount() {
            return 0;
        }
    }
}
