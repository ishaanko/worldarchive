package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.GitCli.bareRepository;
import static dev.ishaanko.worldarchive.e2e.GitCli.git;
import static dev.ishaanko.worldarchive.e2e.GitCli.gitCopy;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteConfig;
import static dev.ishaanko.worldarchive.e2e.TestWorld.bytes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.storage.git.LfsTestServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the player reads when a real Git and a real Git LFS get these answers from a server. */
class UploadMessagesEndToEndTest {
    private static final String SAFE = " This computer's Git copy is safe. Git command failed: ";
    @TempDir
    Path root;
    private Path remote;
    private Path repository;
    private Engine engine;
    private TestWorld world;
    private BackupId backupId;
    private LfsTestServer server;
    private String host;

    @BeforeEach
    void backUp() throws Exception {
        remote = bareRepository(root.resolve("remote.git"));
        world = TestWorld.create(root.resolve("saves"), "Messages");
        world.write("region/r.0.0.mca", bytes(2_000, 1));
        engine = new Engine(root, new Engine.TestClock(Instant.parse("2026-09-01T08:00:00Z")),
                remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC), SourceCaptureObserver.NONE);
        backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        server = new LfsTestServer();
        host = server.url().substring("http://".length());
        repository = engine.git.repositoryFor(world.id());
        git(repository, "config", "lfs.url", server.url());
        git(repository, "config", "lfs.transfer.maxretries", "1");
        // An empty name removes the helpers of this computer, so no test asks for a real password.
        git(repository, "config", "credential.helper", "");
    }

    @AfterEach
    void stop() throws Exception {
        server.close();
        engine.close();
    }

    @Test
    void theStorageForLargeFilesIsUsedUp() throws Exception {
        String github = "This repository exceeded its LFS budget. The account responsible for the budget should"
                + " increase it to restore access.";
        server.refuseQuestions(403, github);

        assertEquals("The remote's storage or bandwidth for large files is used up. Free space or raise the limit"
                + " there, then choose Sync." + SAFE + "batch response: " + github, syncMessage());
    }

    @Test
    void gitIsNotSignedIn() throws Exception {
        String cause = "Git could not sign in to " + host + " on its own. ";
        server.refuseQuestions(401, "Requires authentication");
        String largeFiles = syncMessage();
        assertTrue(largeFiles.startsWith(cause), largeFiles);
        assertTrue(largeFiles.contains(signIn() + ", then choose Sync." + SAFE), largeFiles);

        askServerForTheRepository();
        server.refuseGit(401, "");
        String repository = syncMessage();
        assertTrue(repository.startsWith(cause) && repository.endsWith(signIn() + ", then choose Sync." + SAFE
                + "fatal: could not read Username for '" + server.url() + "': terminal prompts disabled"), repository);
    }

    @Test
    void theStoredPasswordIsRefused() throws Exception {
        askServerForTheRepository();
        server.refuseGit(401, "");
        git(repository, "config", "--add", "credential.helper",
                "!f() { echo username=player; echo password=hunter2-secret; }; f");

        String message = syncMessage();

        assertTrue(message.startsWith(host + " refused the user name, password or token that Git used. "), message);
        assertTrue(message.contains(signIn() + ", then choose Sync." + SAFE), message);
        assertTrue(message.contains("fatal: Authentication failed for "), message);
        assertTrue(!message.contains("hunter2"), message);
    }

    @Test
    void thereIsNoRepository() throws Exception {
        askServerForTheRepository();

        assertEquals(host + " has no repository at this address, or the account that Git uses may not open it. Check"
                + " the Git remote's address and the account, then choose Sync." + SAFE + "fatal: repository '"
                + server.url() + "/world.git/' not found", syncMessage());
    }

    @Test
    void theAccountMayNotUseTheRepository() throws Exception {
        String denied = host + " did not allow this. Check that the account or token that Git uses may read"
                + " the repository, and write to it for uploads, then choose Sync." + SAFE;
        server.refuseQuestions(403, "");
        assertTrue(syncMessage().startsWith(denied + "batch response: "), syncMessage());

        askServerForTheRepository();
        server.refuseGit(403, "");
        assertTrue(syncMessage().startsWith(denied + "fatal: unable to access "), syncMessage());
    }

    /** Sync cannot help: the file is in the backup outside Git LFS. The line is the one of GitHub. */
    @Test
    void aFileOutsideGitLfsIsOverTheLimitOfGitHub() throws Exception {
        String github = "error: File data/big.sqlite is 512.00 MB; this exceeds GitHub's file size limit of 100.00 MB";
        Path hook = remote.resolve("hooks/pre-receive");
        Files.createDirectories(hook.getParent());
        Files.writeString(hook, "#!/bin/sh\necho \"" + github + "\" >&2\nexit 1\n");
        hook.toFile().setExecutable(true);

        String message = syncMessage();

        assertTrue(message.startsWith("A file in this backup is over GitHub's limit for files outside Git LFS. Add its"
                + " type to \"LFS patterns\" in the settings and make a new backup." + SAFE), message);
        assertTrue(message.contains(github) && !message.contains("Sync"), message);
    }

    @Test
    void theServerAsksToWait() throws Exception {
        String wait = "The remote got too many requests and asks Git to wait. Wait a while, then choose Sync.";
        server.refuseQuestions(429, "");
        assertTrue(syncMessage().startsWith(wait + SAFE + "batch response: "), syncMessage());

        askServerForTheRepository();
        server.refuseGit(429, "");
        assertTrue(syncMessage().startsWith(wait + SAFE + "fatal: unable to access "), syncMessage());
    }

    @Test
    void aFileIsTooLargeForTheServer() throws Exception {
        server.refuseQuestions(413, "");

        String message = syncMessage();

        assertTrue(message.startsWith("The remote refused a file because it is too large for that server. Raise the"
                + " upload limit there or use another server, then choose Sync." + SAFE), message);
    }

    @Test
    void theServerCannotBeReached() throws Exception {
        askForTheRepositoryAt("http://world.invalid/world.git");

        String message = syncMessage();

        assertTrue(message.startsWith("This computer could not reach world.invalid. Check the internet connection and"
                + " the Git remote's address, then choose Sync." + SAFE + "fatal: unable to access "), message);
    }

    @Test
    void anUnknownReasonStaysAsGitPrintedIt() throws Exception {
        server.refuseQuestions(403, "Pushing is paused for the night.");

        assertEquals("Git command failed: batch response: Pushing is paused for the night. This computer's Git copy"
                + " is safe. Sync the backup to try the upload again.", syncMessage());
    }

    private String signIn() {
        return "Choose Sync and use Git's sign-in window. If none opens, run \"echo url=" + server.url()
                + "/ | git credential fill | git credential approve\" in a terminal (copy it from the README)";
    }

    private void askServerForTheRepository() throws Exception {
        askForTheRepositoryAt(server.url() + "/world.git");
    }

    private void askForTheRepositoryAt(String url) throws Exception {
        git(repository, "config", "url." + url + ".insteadOf", remote.toString());
    }

    private String syncMessage() throws Exception {
        await(engine.recovery.syncBackups(world.id(), List.of(backupId), ProgressListener.NO_OP));
        DestinationResult copy = gitCopy(engine.catalog.find(backupId).orElseThrow().result());
        assertEquals(DestinationStatus.PENDING_SYNC, copy.status());
        return copy.message().orElseThrow();
    }
}
