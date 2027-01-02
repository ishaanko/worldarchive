package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.GitCli.bareRepository;
import static dev.ishaanko.worldarchive.e2e.GitCli.git;
import static dev.ishaanko.worldarchive.e2e.GitCli.gitCopy;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteBranches;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteConfig;
import static dev.ishaanko.worldarchive.e2e.TestWorld.bytes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.storage.git.LfsTestServer;
import dev.ishaanko.worldarchive.support.Digests;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Sync against a real Git server that wants a sign-in, with a credential helper that behaves like the real one. */
class SignInEndToEndTest {
    private static final String WAITING = "Waiting for the sign-in in Git's own window.";
    @TempDir
    Path root;
    private final List<String> progress = new CopyOnWriteArrayList<>();
    private final List<BackupId> made = new ArrayList<>();
    private Path remote;
    private Path helper;
    private Engine engine;
    private TestWorld world;
    private LfsTestServer server;

    /** The first upload goes to the folder, because only a backup makes the repository that is set up here. */
    @BeforeEach
    void setUp() throws Exception {
        remote = bareRepository(root.resolve("world.git"));
        helper = Files.createDirectory(root.resolve("helper"));
        server = new LfsTestServer();
        world = TestWorld.create(root.resolve("saves"), "Sign In");
        engine = new Engine(root, new Engine.TestClock(Instant.parse("2026-09-01T08:00:00Z")),
                remoteConfig(world, remote, RemoteUpload.EVERY_BACKUP), SourceCaptureObserver.NONE);
        engine.backupNow(world, BackupTrigger.MANUAL);
        Path repository = engine.git.repositoryFor(world.id());
        git(repository, "config", "lfs.url", server.url());
        git(repository, "config", "url." + server.url() + "/world.git.insteadOf", remote.toString());
        // An empty name removes the helpers of this computer, so no test asks for a real password.
        git(repository, "config", "credential.helper", "");
        git(repository, "config", "--add", "credential.helper", FakeCredentialManager.command(helper));
    }

    @AfterEach
    void stop() throws Exception {
        engine.close();
        server.close();
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,false", "true,true", "false,true"})
    void oneWindowUploadsAllBackupsOfASync(boolean publicRepository, boolean wrongPasswordSaved) throws Exception {
        server.serve(remote, publicRepository, true);
        backUp(3);
        if (wrongPasswordSaved) {
            Files.writeString(helper.resolve("saved"), "username=player\npassword=old\n");
        }
        answer("player:good");

        List<BackupResult> synced = await(sync(made));

        synced.forEach(result -> assertEquals(SyncStatus.SYNCED, gitCopy(result).syncStatus(), result.toString()));
        assertEquals(1, FakeCredentialManager.windows(helper).size());
        assertTrue(remoteBranches(remote).keySet().containsAll(made));
        for (int index = 0; index < made.size(); index++) {
            assertTrue(server.stored.contains(Digests.hex(Digests.sha256().digest(largeFile(index)))), "file " + index);
        }
        assertTrue(progress.stream().anyMatch(text -> text.startsWith(WAITING)), progress.toString());
        assertFalse(progress.getLast().startsWith(WAITING), progress.toString());
    }

    /** The message is the usual one, or says what the server has against the account that the player used. */
    @ParameterizedTest
    @CsvSource({
        "close, Git could not sign in to ",
        "player:wrong, refused Git",
        "player:good, did not allow this"})
    void aSignInThatFailsLeavesTheBackupsWaitingAndAsksOnce(String answer, String message) throws Exception {
        server.serve(remote, false, false);
        backUp(2);
        answer(answer);

        List<BackupResult> synced = await(sync(made));

        DestinationResult first = gitCopy(synced.getFirst());
        assertTrue(first.message().orElseThrow().contains(message), first.toString());
        assertFalse(first.message().orElseThrow().contains("wrong"), "the password stays out of the message");
        synced.forEach(result -> assertEquals(SyncStatus.PENDING, gitCopy(result).syncStatus(), result.toString()));
        assertEquals(1, FakeCredentialManager.windows(helper).size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCancelAndAQuitCloseTheWindowAtOnce(boolean quit) throws Exception {
        server.serve(remote, true, true);
        backUp(1);
        answer(FakeCredentialManager.WAIT);
        CompletableFuture<List<BackupResult>> sync = sync(made);
        while (FakeCredentialManager.windows(helper).isEmpty() && !sync.isDone()) {
            Thread.sleep(25);
        }
        ProcessHandle window = ProcessHandle.of(FakeCredentialManager.windows(helper).getFirst()).orElseThrow();
        // Other tests run Git at the same time, so only the command that opened this window counts.
        ProcessHandle command = Stream.iterate(window, process -> process.parent().orElseThrow())
                .filter(process -> process.parent().equals(Optional.of(ProcessHandle.current())))
                .findFirst().orElseThrow();
        List<ProcessHandle> started = Stream.concat(Stream.of(command), command.descendants()).toList();

        if (quit) {
            engine.graph.stopForQuit();
        } else {
            sync.cancel(true);
        }

        sync.handle((result, failure) -> null).get(10, TimeUnit.SECONDS);
        window.onExit().get(5, TimeUnit.SECONDS);
        for (ProcessHandle process : started) {
            process.onExit().get(5, TimeUnit.SECONDS);
        }
        assertEquals(1, FakeCredentialManager.windows(helper).size());
        DestinationResult copy = gitCopy(engine.catalog.find(made.getFirst()).orElseThrow().result());
        assertEquals(SyncStatus.PENDING, copy.syncStatus());
        assertTrue(copy.message().orElseThrow().startsWith(
                quit ? "Git could not sign in to " : "The upload was cancelled"), copy.toString());
    }

    @Test
    void anUploadThatThePlayerDidNotAskForOpensNoWindow() throws Exception {
        server.serve(remote, false, true);
        answer("player:good");

        backUp(1);
        BackupResult onExit = engine.backupNow(world, BackupTrigger.WORLD_EXIT);
        engine.delete(made.getFirst(), update -> { });

        assertTrue(gitCopy(onExit).message().orElseThrow().startsWith("Git could not sign in to "), onExit.toString());
        assertEquals(List.of(), FakeCredentialManager.windows(helper));
    }

    /** Each upload fails without a window, as before the player signed in for the first time. */
    private void backUp(int count) throws Exception {
        for (int index = 0; index < count; index++) {
            engine.clock.advance(Duration.ofMinutes(1));
            world.write("region/r.0.0.mca", largeFile(index));
            BackupResult result = engine.backupNow(world, BackupTrigger.MANUAL);
            assertEquals(SyncStatus.PENDING, gitCopy(result).syncStatus(), result.toString());
            made.add(result.backupId());
        }
    }

    private void answer(String answer) throws Exception {
        Files.writeString(helper.resolve("answer"), answer);
    }

    private CompletableFuture<List<BackupResult>> sync(List<BackupId> backups) {
        return engine.recovery.syncBackups(world.id(), backups, this::record).toCompletableFuture();
    }

    private void record(OperationProgress update) {
        progress.add(update.message());
    }

    private static byte[] largeFile(int index) {
        return bytes(2_000, 10 + index);
    }
}
