package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.GitCli.git;
import static dev.ishaanko.worldarchive.e2e.GitCli.gitCopy;
import static dev.ishaanko.worldarchive.e2e.TestWorld.assertSameFiles;
import static dev.ishaanko.worldarchive.e2e.TestWorld.bytes;
import static dev.ishaanko.worldarchive.e2e.TestWorld.deleteTree;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.core.SourceCaptureObserver;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.storage.git.GitBackendSettings;
import dev.ishaanko.worldarchive.storage.git.GitCommandTimeoutException;
import dev.ishaanko.worldarchive.storage.git.GitRemoteProofResult;
import dev.ishaanko.worldarchive.storage.git.LfsTestServer;
import dev.ishaanko.worldarchive.storage.git.SystemGitCommandRunner;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.management.CleanupPlan;
import dev.ishaanko.worldarchive.storage.management.CleanupRequest;
import dev.ishaanko.worldarchive.storage.management.CleanupResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Cleanups that leave a backup only on its remote, which first has to prove that it can give the backup back. */
class CleanupRemoteProofEndToEndTest {
    private static final StoragePolicy TIGHT = new StoragePolicy(1_024, 1, 0, 0);
    private static final String OWN_FILE = "region/r.5.5.mca";
    private static final String FILE_OF_MIDDLE_AND_NEWEST = "region/r.7.7.mca";
    private static final String FILE_OF_ALL = "region/r.0.0.mca";
    @TempDir
    Path root;
    private Path remote;
    private LfsTestServer server;
    private TestWorld world;
    private Engine engine;
    /** Oldest first. The last has a local Git copy; the others have a ZIP here and their Git copy on the remote. */
    private final List<BackupId> made = new ArrayList<>();
    private final List<Map<String, byte[]>> files = new ArrayList<>();

    @BeforeEach
    void start() throws Exception {
        remote = GitCli.bareRepository(root.resolve("remote.git"));
        server = new LfsTestServer();
        world = TestWorld.create(root.resolve("saves"), "Proven");
    }

    @AfterEach
    void stop() throws Exception {
        server.close();
        engine.close();
    }

    private enum Problem {
        DAMAGED_THERE("missing or damaged on the Git remote"),
        MISSING_THERE("missing or damaged on the Git remote"),
        BRANCH_GONE("no longer has this backup"),
        DOWNLOADED_BUT_UPLOAD_REFUSED("did not take 1 of");

        private final String reason;

        Problem(String reason) {
            this.reason = reason;
        }
    }

    @ParameterizedTest
    @EnumSource
    void onlyTheBackupThatTheRemoteCannotProveKeepsItsZip(Problem problem) throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        BackupId kept = made.get(1);
        switch (problem) {
            case DAMAGED_THERE -> server.damage(objectOf(1, OWN_FILE));
            case MISSING_THERE -> server.stored.remove(objectOf(1, OWN_FILE));
            case BRANCH_GONE -> git(remote, "update-ref", "-d", GitCli.remoteBranch(remote, kept));
            case DOWNLOADED_BUT_UPLOAD_REFUSED -> {
                server.stored.remove(objectOf(1, FILE_OF_MIDDLE_AND_NEWEST));
                server.refuse(objectOf(1, FILE_OF_MIDDLE_AND_NEWEST), Integer.MAX_VALUE);
            }
            default -> throw new AssertionError(problem);
        }
        BackupRecord record = engine.catalog.find(kept).orElseThrow();
        String branches = git(remote, "for-each-ref");
        Set<Path> storedHere = objectsHere();

        CleanupResult result = cleanUp(Set.copyOf(made.subList(0, 3)));

        assertEquals(Set.of(kept), result.failures().keySet(), result.failures().toString());
        assertTrue(result.failures().get(kept).contains(problem.reason), result.failures().toString());
        assertEquals(record, engine.catalog.find(kept).orElseThrow());
        assertEquals(2, zips().size(), "the kept backup and the newest");
        assertEquals(branches, git(remote, "for-each-ref"));
        assertNothingDownloadedStays(storedHere);
        // Only the ZIP is left to give the kept backup back, and only the remote to give the others.
        deleteTree(engine.git.repositoryFor(world.id()));
        assertSameFiles(files.get(1), restored(kept));
        git(remote, "config", "lfs.url", server.url());
        for (int backup : List.of(0, 2)) {
            restoreFromServer(backup);
        }
    }

    private enum Step {
        LISTING, DOWNLOAD, UPLOAD
    }

    /** Only closing the game stops a cleanup. */
    @ParameterizedTest
    @EnumSource
    void aCleanupThatIsStoppedWhileItChecksDeletesNothingAndLeavesNoDownload(Step step) throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        Path repository = engine.git.repositoryFor(world.id());
        Path listing = root.resolve("listing");
        switch (step) {
            case LISTING -> git(repository, "config", "remote.origin.uploadpack",
                    "touch '" + listing.toString().replace('\\', '/') + "'; sleep 60; git-upload-pack");
            case DOWNLOAD -> server.silentAfter(0);
            case UPLOAD -> {
                server.stored.remove(objectOf(1, FILE_OF_MIDDLE_AND_NEWEST));
                server.hangAfter(0);
            }
            default -> throw new AssertionError(step);
        }
        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        List<BackupRecord> before = engine.records(world.id());
        Set<Path> storedHere = objectsHere();
        CompletableFuture<CleanupResult> cleanup = engine.cleanup.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.copyOf(made.subList(0, 3)))).toCompletableFuture();
        if (step == Step.LISTING) {
            waitFor(listing);
        } else {
            assertTrue(server.waiting.await(30, TimeUnit.SECONDS));
        }

        engine.close();

        assertTrue(cleanup.isCompletedExceptionally());
        engine = start(RemoteUpload.EVERY_BACKUP);
        assertEquals(before, engine.records(world.id()));
        assertEquals(4, zips().size());
        assertNothingDownloadedStays(storedHere);
    }

    /** A remote that is a folder takes any bytes under any name, so a damaged file must not get that far. */
    @Test
    void aDamagedLocalCopyNeitherRepairsTheRemoteNorIsDeleted() throws Exception {
        world.write(OWN_FILE, bytes(3_000, 1));
        engine = start(RemoteUpload.EVERY_BACKUP);
        made.add(verifiedBackup());
        engine.clock.advance(Duration.ofDays(1));
        world.write(OWN_FILE, bytes(3_000, 2));
        made.add(verifiedBackup());
        Path here = GitCli.lfsObject(engine.git.repositoryFor(world.id()), bytes(3_000, 1));
        Path there = GitCli.lfsObject(remote, bytes(3_000, 1));
        Files.delete(there);
        assertTrue(here.toFile().setWritable(true));
        Files.write(here, bytes(3_000, 99));

        CleanupResult result = cleanUp(Set.of(made.getFirst()));

        assertEquals(Set.of(made.getFirst()), result.failures().keySet());
        assertFalse(Files.exists(there));
        assertEquals(2, zips().size());
        assertEquals(2, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
    }

    @Test
    void aDownloadedFileThatIsCutShortBeforeTheEndNeverReplacesTheGoodOneOnTheRemote() throws Exception {
        engine = start(RemoteUpload.EVERY_BACKUP);
        for (int day = 0; day < 3; day++) {
            world.write(OWN_FILE, bytes(3_000, 200 + day));
            files.add(world.files());
            made.add(verifiedBackup());
            if (day < 2) {
                assertEquals(Map.of(), cleanUp(Set.of(made.getLast())).failures(), "its ZIP stays");
            }
            engine.clock.advance(Duration.ofDays(1));
        }
        // The third answer belongs to the second download, when only the first backup's file is here.
        Path answers = root.resolve("answers");
        uploadPack("""
                echo x >> '%s'
                for file in '%s' '%s'; do
                    if [ $(wc -l < '%s') -eq 3 ] && [ -f "$file" ]; then rm -f "$file"; echo cut > "$file"; fi
                done
                git-upload-pack "$@"
                """.formatted(portable(answers), portable(ownFileHere(0)), portable(ownFileHere(1)), portable(answers)));

        CleanupResult result = cleanUp(Set.copyOf(made.subList(0, 2)));

        assertEquals(1, result.failures().size(), result.failures().toString());
        BackupId kept = result.failures().keySet().iterator().next();
        assertTrue(result.failures().get(kept).contains("cut short on this computer"), result.failures().toString());
        assertEquals(2, zips().size());
        for (int backup : List.of(0, 1)) {
            byte[] own = files.get(backup).get(OWN_FILE);
            assertArrayEquals(own, Files.readAllBytes(GitCli.lfsObject(remote, own)));
            assertSameFiles(files.get(backup), restored(made.get(backup)));
        }
    }

    /** The other computer deletes the newest backup while this one still downloads an older one. */
    @Test
    void aBackupThatLeavesTheRemoteDuringTheCheckKeepsItsCopies() throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        BackupId alsoHere = made.getLast();
        world.write(OWN_FILE, bytes(3_000, 400));
        made.add(verifiedBackup());
        String branch = GitCli.remoteBranch(remote, alsoHere);
        afterEachAnswer("git --git-dir='" + portable(remote) + "' update-ref -d " + branch);

        CleanupResult result = cleanUp(Set.of(made.getFirst(), alsoHere));

        assertEquals(Set.of(alsoHere), result.failures().keySet(), result.failures().toString());
        assertEquals(4, zips().size());
        assertEquals(2, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
        assertSameFiles(files.getLast(), restored(alsoHere));
    }

    /** Compaction can take minutes, so none may run between the last look at the remote and the deletion. */
    @Test
    void gitCompactsOnlyAfterTheLocalCopiesAreGone() throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        BackupId alsoHere = made.getLast();
        world.write(OWN_FILE, bytes(3_000, 400));
        made.add(verifiedBackup());
        Path repository = engine.git.repositoryFor(world.id());
        script(repository.resolve("worldarchive/hooks/reference-transaction"), """
                cat > '%s'
                if [ -f '%s/gc.pid' ] && git --git-dir='%s' show-ref --quiet '%s'; then
                    git --git-dir='%s' update-ref -d '%s'
                fi
                """.formatted(portable(root.resolve("refs")), portable(repository), portable(repository),
                "refs/heads/worldarchive/" + world.id() + "/" + alsoHere, portable(remote),
                GitCli.remoteBranch(remote, alsoHere)));

        CleanupResult result = cleanUp(Set.of(made.getFirst(), alsoHere));

        assertEquals(Map.of(), result.failures());
        assertSameFiles(files.getLast(), restored(alsoHere));
    }

    private enum LostZip {
        LABELED, NEWEST
    }

    /** A synced or shared ZIP folder can change while the cleanup still downloads another backup. */
    @ParameterizedTest
    @EnumSource
    void aZipThatDisappearsDuringTheCheckKeepsTheLocalGitCopy(LostZip lost) throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        BackupId labeled = await(engine.backup(world, BackupTrigger.MANUAL, Optional.of("Base"))).backupId();
        engine.clock.advance(Duration.ofDays(1));
        world.write(OWN_FILE, bytes(3_000, 400));
        BackupId newest = verifiedBackup();
        BackupId relying = lost == LostZip.LABELED ? labeled : newest;
        afterEachAnswer("rm -f '" + portable(zipOf(relying)) + "'");
        Set<Path> storedHere = objectsHere();
        Set<BackupId> selected = Set.of(made.getFirst(), labeled, newest);

        if (lost == LostZip.LABELED) {
            CleanupResult result = cleanUp(selected);
            assertEquals(Set.of(labeled), result.failures().keySet(), result.failures().toString());
            assertTrue(result.failures().get(labeled).contains("ZIP copy of this backup changed or disappeared"));
            assertSameFiles(files.getLast(), restored(labeled));
        } else {
            ExecutionException refused = assertThrows(ExecutionException.class, () -> cleanUp(selected));
            assertTrue(refused.getCause().getMessage().contains("nothing was deleted"), refused.toString());
            assertEquals(3, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
            assertEquals(5, zips().size());
            assertEquals(storedHere, objectsHere());
        }
    }

    private enum LostPart {
        LARGE_FILE, SNAPSHOT
    }

    @ParameterizedTest
    @EnumSource
    void aLocalGitCopyThatLosesAPartDuringTheCheckKeepsTheZip(LostPart lost) throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        BackupId onlyHere = made.getLast();
        git(remote, "update-ref", "-d", GitCli.remoteBranch(remote, onlyHere));
        // Cleanup offers only the ZIP of a backup whose Git copy exists although Git was recorded as failed.
        engine.catalog.update(onlyHere, record -> record.withDestinations(List.of(
                DestinationResult.failed(DestinationType.GIT, "Git failed after the snapshot was published"),
                record.result().destination(DestinationType.ZIP).orElseThrow())));
        world.write(OWN_FILE, bytes(3_000, 400));
        made.add(verifiedBackup());
        afterEachAnswer(lost == LostPart.LARGE_FILE
                ? "rm -f '" + portable(ownFileHere(3)) + "'"
                : "git --git-dir='" + portable(engine.git.repositoryFor(world.id()))
                        + "' update-ref -d refs/heads/worldarchive/" + world.id() + "/" + onlyHere);

        CleanupResult result = cleanUp(Set.of(made.getFirst(), onlyHere));

        assertEquals(Set.of(onlyHere), result.failures().keySet(), result.failures().toString());
        assertSameFiles(files.getLast(), restored(onlyHere));
    }

    @Test
    void nothingIsDeletedWhenTheNewestVerifiedBackupLosesALargeFileDuringTheCheck() throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        BackupId newest = made.getLast();
        engine.catalog.update(newest, record -> record.withDestinations(List.of(gitCopy(record.result()))));
        Files.delete(zipOf(newest));
        afterEachAnswer("rm -f '" + portable(ownFileHere(3)) + "'");

        ExecutionException refused = assertThrows(ExecutionException.class, () -> cleanUp(Set.of(made.getFirst())));

        assertTrue(refused.getCause().getMessage().contains("nothing was deleted"), refused.toString());
        assertEquals(3, zips().size());
    }

    @Test
    void aLargeFileThatTheRemoteLosesAfterItsProofIsSentAgain() throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        Path answers = root.resolve("answers");
        Path secondDownload = root.resolve("second-download");
        Path goOn = root.resolve("go-on");
        uploadPack("""
                echo x >> '%s'
                if [ $(wc -l < '%s') -eq 3 ]; then
                    touch '%s'
                    while [ ! -f '%s' ]; do sleep 0.05; done
                fi
                git-upload-pack "$@"
                """.formatted(portable(answers), portable(answers), portable(secondDownload), portable(goOn)));
        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        CompletableFuture<CleanupResult> cleanup = engine.cleanup.applyCleanup(
                new CleanupRequest(plan.confirmationToken(), Set.copyOf(made.subList(0, 2)))).toCompletableFuture();
        waitFor(secondDownload);
        int provenFirst = plan.items().stream().map(item -> made.indexOf(item.backupId()))
                .filter(backup -> backup < 2).findFirst().orElseThrow();
        assertTrue(Files.exists(ownFileHere(provenFirst)), "it was downloaded for the proof");
        assertTrue(server.stored.remove(objectOf(provenFirst, OWN_FILE)));
        Files.createFile(goOn);

        CleanupResult result = await(cleanup);

        assertEquals(Map.of(), result.failures());
        assertEquals(2, zips().size());
        git(remote, "config", "lfs.url", server.url());
        restoreFromServer(0);
        restoreFromServer(1);
    }

    @Test
    void aRemoteThatLeavesBeforeTheEndKeepsTheReasonsThatWereFound() throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        server.stored.remove(objectOf(1, OWN_FILE));
        Path answers = root.resolve("answers");
        // The branches and one download for each backup, but not the branches again.
        uploadPack("""
                echo x >> '%s'
                [ $(wc -l < '%s') -le 3 ] || exit 1
                git-upload-pack "$@"
                """.formatted(portable(answers), portable(answers)));

        CleanupResult result = cleanUp(Set.of(made.get(0), made.get(1)));

        assertEquals(4, Files.readAllLines(answers).size());
        assertTrue(result.failures().get(made.get(0)).contains("could not be reached"), result.failures().toString());
        assertTrue(result.failures().get(made.get(1)).contains(Problem.MISSING_THERE.reason), result.failures().toString());
        assertEquals(4, zips().size());
    }

    /** The time limit is minutes long in the game, so one wait has to answer for every backup. */
    @Test
    void aRemoteThatStopsAnsweringProvesNothingAndIsWaitedForOnce() throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        Set<Path> storedHere = objectsHere();
        server.silentAfter(0);
        GitBackendSettings impatient = new GitBackendSettings(true, engine.git.repositoryRoot(), FolderOrigin.DEFAULT,
                "git", "origin", Optional.empty(), GitDestinationConfig.DEFAULT_LFS_PATTERNS, Duration.ofSeconds(2),
                1_024 * 1_024);
        List<BackupManifest> remoteOnly = new ArrayList<>();
        for (BackupId backupId : made.subList(0, 3)) {
            remoteOnly.add(engine.catalog.find(backupId).orElseThrow().manifest());
        }
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            WorldGitSnapshotStore store = new WorldGitSnapshotStore(
                    impatient, Map.of(world.id(), remote.toString()), new SystemGitCommandRunner(), executor);

            GitRemoteProofResult result = await(store.proveRemoteCopies(world.id(), remoteOnly));
            store.compactNow(world.id());

            assertEquals(Map.of(), result.copies());
            assertEquals(Set.copyOf(made.subList(0, 3)), result.problems().keySet());
            result.problems().values().forEach(problem ->
                    assertTrue(GitCommandTimeoutException.isReasonOf(problem), problem));
        }
        assertEquals(1, server.unanswered.get());
        assertNothingDownloadedStays(storedHere);
    }

    @Test
    void aDownloadThatGitCannotClearIsReportedAndGoesWithTheNextCleanup() throws Exception {
        backups(RemoteUpload.EVERY_BACKUP);
        Set<Path> storedHere = objectsHere();
        Path repository = engine.git.repositoryFor(world.id());
        String lost = git(repository, "rev-parse",
                "refs/heads/worldarchive/" + world.id() + "/" + made.getLast() + ":level.dat").strip();
        Path object = repository.resolve("objects").resolve(lost.substring(0, 2)).resolve(lost.substring(2));
        byte[] contents = Files.readAllBytes(object);
        assertTrue(object.toFile().setWritable(true), "Windows does not delete a read-only file");
        Files.delete(object);

        CleanupResult result = cleanUp(Set.of(made.getFirst()));

        assertEquals(Map.of(), result.failures());
        assertTrue(result.warning().orElseThrow().contains("could not free"), result.toString());
        assertNotEquals(storedHere, objectsHere());
        Files.write(object, contents);
        // A game that is killed during a download also leaves the private ref.
        git(repository, "update-ref", "refs/worldarchive/left", "refs/heads/worldarchive/" + world.id() + "/"
                + made.getLast());

        CleanupResult next = cleanUp(Set.of(made.get(1)));

        assertEquals(Optional.empty(), next.warning());
        assertNothingDownloadedStays(storedHere);
    }

    @Test
    void aCleanupLeavesTheDaysUploadToTheNextBackup() throws Exception {
        backups(RemoteUpload.ONCE_A_DAY);

        CleanupResult result = cleanUp(Set.copyOf(made.subList(0, 3)));

        assertTrue(result.failures().isEmpty(), result.failures().toString());
        BackupId first = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        assertEquals(SyncStatus.SYNCED, gitCopy(engine.catalog.find(first).orElseThrow().result()).syncStatus());
    }

    /** One backup a day; the clock ends on the day after the last. */
    private void backups(RemoteUpload upload) throws Exception {
        engine = start(upload);
        for (int day = 0; day < 4; day++) {
            world.write("level.dat", bytes(4_096, 100 + day));
            world.write(OWN_FILE, bytes(3_000, 200 + day));
            world.write(FILE_OF_MIDDLE_AND_NEWEST, bytes(3_000, day % 2 == 1 ? 300 : 301 + day));
            files.add(world.files());
            made.add(verifiedBackup());
            if (day == 0) {
                useServer(engine.git.repositoryFor(world.id()));
                await(engine.recovery.syncBackup(made.getFirst(), ProgressListener.NO_OP));
            }
            if (day < 3) {
                assertEquals(Map.of(), cleanUp(Set.of(made.getLast())).failures(), "its ZIP stays");
            }
            engine.clock.advance(Duration.ofDays(1));
        }
        assertEquals(1, await(engine.git.listSnapshots(Optional.of(world.id()))).size());
        assertEquals(4, zips().size());
    }

    private void afterEachAnswer(String command) throws Exception {
        uploadPack("git-upload-pack \"$@\"\n" + command + "\n");
    }

    private void uploadPack(String commands) throws Exception {
        Path script = script(root.resolve("upload-pack"), commands);
        git(engine.git.repositoryFor(world.id()), "config", "remote.origin.uploadpack", portable(script));
    }

    private static Path script(Path file, String commands) throws Exception {
        Files.writeString(file, "#!/bin/sh\n" + commands);
        assertTrue(file.toFile().setExecutable(true));
        return file;
    }

    private static String portable(Path path) {
        return path.toString().replace('\\', '/');
    }

    private void useServer(Path repository) throws Exception {
        git(repository, "config", "lfs.url", server.url());
        git(repository, "config", "lfs.transfer.maxretries", "1");
    }

    private Engine start(RemoteUpload upload) {
        WorldArchiveConfig both = Engine.defaultConfig(
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), TIGHT));
        GitDestinationConfig git = both.git();
        return new Engine(root, new Engine.TestClock(Instant.parse("2026-09-01T08:00:00Z")),
                both.withGit(new GitDestinationConfig(
                        git.enabled(), git.repository(), git.remoteName(), git.triggers(), git.lfsPatterns(), upload)),
                SourceCaptureObserver.NONE);
    }

    private BackupId verifiedBackup() throws Exception {
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        await(engine.recovery.verifyBackup(backupId, ProgressListener.NO_OP));
        return backupId;
    }

    /** None of the selected backups may be announced as losing its last copy. */
    private CleanupResult cleanUp(Set<BackupId> selected) throws Exception {
        CleanupPlan plan = await(engine.cleanup.prepareCleanup(world.id()));
        assertTrue(plan.items().stream().noneMatch(item ->
                selected.contains(item.backupId()) && item.removesRestorePoint()), plan.items().toString());
        return await(engine.cleanup.applyCleanup(new CleanupRequest(plan.confirmationToken(), selected)));
    }

    private Path restored(BackupId backupId) throws Exception {
        return await(engine.recovery.restoreBackup(new RestoreBackupRequest(backupId, engine.saves, "Back " + backupId),
                ProgressListener.NO_OP)).restoredWorldDirectory();
    }

    private void restoreFromServer(int backup) throws Exception {
        Path clone = root.resolve("clone" + backup);
        git(clone, "init", "--bare", "--quiet");
        git(clone, "config", "lfs.url", server.url());
        git(clone, "fetch", "--quiet", remote.toString(), GitCli.remoteBranch(remote, made.get(backup)));
        git(clone, "remote", "add", "origin", remote.toString());
        git(clone, "lfs", "fetch", "origin", "FETCH_HEAD");
        byte[] own = files.get(backup).get(OWN_FILE);
        assertArrayEquals(own, Files.readAllBytes(GitCli.lfsObject(clone, own)));
        byte[] shared = files.get(backup).get(FILE_OF_ALL);
        assertArrayEquals(shared, Files.readAllBytes(GitCli.lfsObject(clone, shared)));
    }

    private void assertNothingDownloadedStays(Set<Path> storedBefore) throws Exception {
        assertEquals(storedBefore, objectsHere());
        assertEquals(List.of(made.getLast()), await(engine.git.listSnapshots(Optional.of(world.id()))).stream()
                .map(snapshot -> snapshot.backupId()).toList());
        assertEquals("", git(engine.git.repositoryFor(world.id()), "for-each-ref", "refs/worldarchive/"));
    }

    private String objectOf(int backup, String file) {
        return GitCli.lfsObject(root, files.get(backup).get(file)).getFileName().toString();
    }

    private Set<Path> objectsHere() throws Exception {
        try (Stream<Path> objects = Files.walk(engine.git.repositoryFor(world.id()).resolve("lfs/objects"))) {
            return Set.copyOf(objects.filter(Files::isRegularFile).toList());
        }
    }

    private Path ownFileHere(int backup) {
        return GitCli.lfsObject(engine.git.repositoryFor(world.id()), files.get(backup).get(OWN_FILE));
    }

    private static void waitFor(Path file) throws Exception {
        for (int wait = 0; wait < 600 && !Files.exists(file); wait++) {
            Thread.sleep(50);
        }
        assertTrue(Files.exists(file));
    }

    private Path zipOf(BackupId backupId) throws Exception {
        return zips().stream().filter(path -> path.toString().endsWith(backupId + ".zip")).findFirst().orElseThrow();
    }

    private List<Path> zips() throws Exception {
        try (Stream<Path> archives = Files.walk(engine.zipFolder(world.id()))) {
            return archives.filter(path -> path.toString().endsWith(".zip")).toList();
        }
    }
}
