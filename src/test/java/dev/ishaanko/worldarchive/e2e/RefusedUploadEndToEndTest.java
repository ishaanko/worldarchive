package dev.ishaanko.worldarchive.e2e;

import static dev.ishaanko.worldarchive.e2e.Engine.await;
import static dev.ishaanko.worldarchive.e2e.GitCli.bareRepository;
import static dev.ishaanko.worldarchive.e2e.GitCli.git;
import static dev.ishaanko.worldarchive.e2e.GitCli.gitCopy;
import static dev.ishaanko.worldarchive.e2e.GitCli.remoteBranches;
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
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.storage.git.LfsTestServer;
import dev.ishaanko.worldarchive.storage.git.RegionFileBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A remote that does not take one of a backup's large files; for HTTP 422 Git LFS still reports success. */
class RefusedUploadEndToEndTest {
    private static final String LARGE_FILE = "region/r.5.5.mca";
    @TempDir
    Path root;
    private Path remote;
    private TestWorld world;
    private Engine engine;
    private LfsTestServer server;
    private final Map<Integer, Path> ownObjects = new HashMap<>();

    @BeforeEach
    void start() throws Exception {
        remote = bareRepository(root.resolve("remote.git"));
        world = TestWorld.create(root.resolve("saves"), "Refused");
        engine = new Engine(root, new Engine.TestClock(Instant.parse("2026-09-01T08:00:00Z")),
                remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC), SourceCaptureObserver.NONE);
        server = new LfsTestServer();
    }

    @AfterEach
    void stop() throws Exception {
        server.close();
        engine.close();
    }

    /** With 450 more files, a backup alone goes up in several pushes at once. */
    @ParameterizedTest
    @CsvSource({"422, 0", "400, 0", "422, 450"})
    void aDamagedBackupIsNotSyncedAndANewBackupRepairsIt(int answer, int moreFiles) throws Exception {
        moreFiles(moreFiles);
        List<BackupId> made = backups(4);
        BackupId damaged = made.get(1);
        damage(2);
        server.answerDamagedWith(answer);

        sync(List.of(damaged));

        assertDamagedHere(damaged);
        assertEquals("", git(remote, "for-each-ref"));

        sync(made);

        assertDamagedHere(damaged);
        List<BackupId> whole = List.of(made.get(0), made.get(2), made.get(3));
        assertEquals(whole, List.copyOf(remoteBranches(remote).keySet()));
        for (BackupId backupId : whole) {
            assertEquals(SyncStatus.SYNCED, listed(backupId).syncStatus());
        }

        made.add(backup(2));
        sync(made);

        assertEquals(made, List.copyOf(remoteBranches(remote).keySet()));
        assertEquals(SyncStatus.SYNCED, listed(damaged).syncStatus());
    }

    @Test
    void aRefusedBackupThatIsWholeHereIsNotCalledDamagedAndSyncsOnceTheRemoteTakesIt() throws Exception {
        List<BackupId> made = backups(3);
        String refused = object(2).getFileName().toString();
        server.refuse(refused, Integer.MAX_VALUE);

        sync(made);

        DestinationResult copy = listed(made.get(1));
        assertEquals(DestinationStatus.PENDING_SYNC, copy.status());
        assertTrue(copy.message().orElseThrow().contains("did not take 1 of"), copy.toString());
        assertTrue(copy.message().orElseThrow().contains("Git copy is safe"), copy.toString());
        assertEquals(List.of(made.get(0), made.get(2)), List.copyOf(remoteBranches(remote).keySet()));

        server.refuse(refused, 0);
        sync(made);

        assertEquals(made, List.copyOf(remoteBranches(remote).keySet()));
        assertEquals(SyncStatus.SYNCED, listed(made.get(1)).syncStatus());
    }

    /** The file's name looks like the count that Git LFS prints, and Git LFS also prints the names of missing files. */
    @ParameterizedTest
    @CsvSource({"0, false", "450, false", "0, true"})
    void aFileThatIsGoneHereComesBackFromTheRemoteOrKeepsTheBackupOffIt(int moreFiles, boolean chained)
            throws Exception {
        moreFiles(moreFiles);
        List<BackupId> made = new ArrayList<>();
        List<Path> gone = new ArrayList<>();
        for (int seed = 1; seed <= 2; seed++) {
            world.write("data/x% (3/3) y.dat", bytes(3_000, seed));
            made.add(backup(seed));
            gone.add(GitCli.lfsObject(engine.git.repositoryFor(world.id()), bytes(3_000, seed)));
        }
        if (chained) {
            nameEachAsParentOfTheNext(made);
        }
        sync(made.subList(0, 1));
        Files.delete(gone.get(0));
        Files.delete(gone.get(1));

        sync(made.subList(0, 1));
        sync(made.subList(1, 2));
        sync(made);

        assertEquals(SyncStatus.SYNCED, listed(made.get(0)).syncStatus());
        assertTrue(Files.exists(gone.get(0)), "the file is back");
        assertDamagedHere(made.get(1));
        assertEquals(made.subList(0, 1), List.copyOf(remoteBranches(remote).keySet()));
    }

    /** Reading would find the damage and set the file aside, so what stays in place was not read. */
    @Test
    void aRemoteThatTakesNoFilesAtAllIsNoReasonToReadThem() throws Exception {
        List<BackupId> made = backups(2);
        damage(2);
        server.refuseQuestions(403, "This repository exceeded its LFS budget.");

        sync(made);

        for (BackupId backupId : made) {
            DestinationResult copy = listed(backupId);
            assertEquals(SyncStatus.PENDING, copy.syncStatus());
            assertTrue(copy.message().orElseThrow().contains("exceeded its LFS budget"), copy.toString());
        }
        assertTrue(Files.exists(object(2)));
        assertEquals("", git(remote, "for-each-ref"));
    }

    /** Up to 0.3.1 a backup had the one before it as parent, and a push of its branch sends the objects of both. */
    @ParameterizedTest
    @ValueSource(ints = {0, 450})
    void aDamagedBackupDoesNotHoldBackALaterOneThatNamesItAsParent(int moreFiles) throws Exception {
        moreFiles(moreFiles);
        List<BackupId> made = backups(3);
        nameEachAsParentOfTheNext(made);
        damage(2);

        sync(List.of(made.get(2)));
        assertEquals(List.of(made.get(2)), List.copyOf(remoteBranches(remote).keySet()));
        sync(made);

        assertDamagedHere(made.get(1));
        assertEquals(List.of(made.get(0), made.get(2)), List.copyOf(remoteBranches(remote).keySet()));
        assertEquals(SyncStatus.SYNCED, listed(made.get(2)).syncStatus());
    }

    /** Git LFS prints no count when it has nothing to send. */
    @Test
    void aBackupWithoutLargeFilesOrWithAllOfThemOnTheRemoteSyncs() throws Exception {
        BackupId ordinary = backup(1);
        sync(List.of(ordinary));
        int uploads = server.named.size();
        sync(List.of(ordinary));

        assertEquals(SyncStatus.SYNCED, listed(ordinary).syncStatus());
        assertEquals(2 * uploads, server.named.size(), "the second Sync asks about every file again");

        for (String file : world.files().keySet()) {
            if (file.endsWith(".mca") || file.endsWith(".dat")) {
                world.delete(file);
            }
        }
        BackupId withoutLargeFiles = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        sync(List.of(withoutLargeFiles));

        assertEquals(SyncStatus.SYNCED, listed(withoutLargeFiles).syncStatus());
        assertEquals(2 * uploads, server.named.size(), "there was nothing to ask about");
    }

    /** Version 0.6.0 left a branch on the remote also when the remote had refused some of the large files. */
    @Test
    void aRebuiltListCallsNoBackupSyncedUntilASyncProvedIt() throws Exception {
        List<BackupId> made = backups(3);
        sync(made);
        String missing = object(2).getFileName().toString();
        assertTrue(server.stored.remove(missing));
        server.refuse(missing, Integer.MAX_VALUE);
        engine.close();
        Files.writeString(engine.catalogFile(), "not-json");
        engine = new Engine(root, engine.clock,
                remoteConfig(world, remote, RemoteUpload.ONLY_WITH_SYNC), SourceCaptureObserver.NONE);
        int asked = server.named.size();

        await(engine.imports.rebuildLocal());

        for (BackupId backupId : made) {
            assertEquals(DestinationStatus.SUCCESS, listed(backupId).status());
            assertEquals(SyncStatus.NOT_SYNCED, listed(backupId).syncStatus());
        }
        assertEquals(asked, server.named.size(), "a rebuild uploads nothing");
        assertEquals(made, List.copyOf(remoteBranches(remote).keySet()));

        sync(made);

        assertEquals(SyncStatus.SYNCED, listed(made.get(0)).syncStatus());
        assertEquals(SyncStatus.PENDING, listed(made.get(1)).syncStatus());
        assertEquals(SyncStatus.SYNCED, listed(made.get(2)).syncStatus());
    }

    private void moreFiles(int count) throws IOException {
        for (int file = 0; file < count; file++) {
            world.write("region/r." + file + ".9.mca", bytes(100, 1_000 + file));
        }
    }

    private void nameEachAsParentOfTheNext(List<BackupId> made) throws Exception {
        Path repository = engine.git.repositoryFor(world.id());
        String refs = "refs/heads/worldarchive/" + world.id() + "/";
        for (int backup = 1; backup < made.size(); backup++) {
            String parent = git(repository, "rev-parse", refs + made.get(backup - 1)).strip();
            String commit = git(repository, "cat-file", "commit", refs + made.get(backup))
                    .replaceFirst("\n", "\nparent " + parent + "\n");
            git(repository, "update-ref", refs + made.get(backup), git(repository,
                    commit.getBytes(StandardCharsets.UTF_8), Map.of(),
                    "hash-object", "-t", "commit", "-w", "--stdin").strip());
        }
    }

    private void assertDamagedHere(BackupId backupId) throws Exception {
        DestinationResult copy = listed(backupId);
        assertEquals(DestinationStatus.PENDING_SYNC, copy.status());
        assertEquals(SyncStatus.FAILED, copy.syncStatus());
        assertTrue(copy.message().orElseThrow().contains("damaged on this computer"), copy.toString());
        assertTrue(!copy.message().orElseThrow().contains("safe"), copy.toString());
    }

    /** Backups an hour apart, oldest first; each has one large file of its own. */
    private List<BackupId> backups(int count) throws Exception {
        List<BackupId> made = new ArrayList<>();
        for (int seed = 1; seed <= count; seed++) {
            made.add(backup(seed));
        }
        return made;
    }

    private BackupId backup(int seed) throws Exception {
        world.write(LARGE_FILE, RegionFileBuilder.scattered(3, 1_000 + seed));
        Set<Path> before = storedObjects();
        BackupId backupId = engine.backupNow(world, BackupTrigger.MANUAL).backupId();
        storedObjects().stream().filter(object -> !before.contains(object)).findFirst()
                .ifPresent(added -> ownObjects.put(seed, added));
        engine.clock.advance(Duration.ofHours(1));
        git(engine.git.repositoryFor(world.id()), "config", "lfs.url", server.url());
        git(engine.git.repositoryFor(world.id()), "config", "lfs.transfer.maxretries", "1");
        return backupId;
    }

    private Set<Path> storedObjects() throws IOException {
        Path objects = engine.git.repositoryFor(world.id()).resolve("lfs/objects");
        if (!Files.isDirectory(objects)) {
            return Set.of();
        }
        try (Stream<Path> files = Files.walk(objects)) {
            return files.filter(Files::isRegularFile).collect(Collectors.toSet());
        }
    }

    /** One that the backups before this one do not have. */
    private Path object(int seed) {
        return ownObjects.get(seed);
    }

    /** What a bad disk can do: the size stays right, and only the hash shows it. */
    private void damage(int seed) throws Exception {
        byte[] contents = Files.readAllBytes(object(seed));
        contents[contents.length / 2] ^= 1;
        assertTrue(object(seed).toFile().setWritable(true));
        Files.write(object(seed), contents);
    }

    private void sync(List<BackupId> backupIds) throws Exception {
        await(engine.recovery.syncBackups(world.id(), backupIds, ProgressListener.NO_OP));
    }

    private DestinationResult listed(BackupId backupId) throws Exception {
        return gitCopy(engine.catalog.find(backupId).orElseThrow().result());
    }
}
