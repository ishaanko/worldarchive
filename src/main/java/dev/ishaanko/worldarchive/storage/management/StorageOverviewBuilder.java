package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.model.ArtifactOwnership;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitSnapshot;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.zip.ZipArchiveSize;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStore;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStoreResolver;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import dev.ishaanko.worldarchive.support.Digests;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StorageOverviewBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final long REVIEW_WINDOW_DAYS = 30;

    private final Supplier<WorldArchiveConfig> config;
    private final BackupCatalog catalog;
    private final WorldGitSnapshotStore git;
    private final ZipBackupStoreResolver zipStores;
    private final FileStorageHistoryStore history;
    private final Clock clock;
    private final ZoneId zoneId;

    StorageOverviewBuilder(
            Supplier<WorldArchiveConfig> config,
            BackupCatalog catalog,
            WorldGitSnapshotStore git,
            ZipBackupStoreResolver zipStores,
            FileStorageHistoryStore history,
            Clock clock,
            ZoneId zoneId) {
        this.config = config;
        this.catalog = catalog;
        this.git = git;
        this.zipStores = zipStores;
        this.history = history;
        this.clock = clock;
        this.zoneId = zoneId;
    }

    Optional<WorldConfig> world(WorldId worldId) {
        return config.get().worlds().stream().filter(world -> world.worldId().equals(worldId)).findFirst();
    }

    Snapshot snapshot(WorldId worldId) throws Exception {
        WorldConfig world = world(worldId).orElseThrow(() -> new IOException(
                "Storage budgets are available only for configured worlds"));
        List<BackupRecord> records = catalog.list(worldId);
        ZipBackupStore zipStore = zipStores.store(worldId);
        Map<BackupId, ZipArchiveSize> zipArchives = new HashMap<>();
        List<ZipArchiveSize> archives = zipStore.listSizes(worldId);
        archives.forEach(archive -> zipArchives.put(archive.backupId(), archive));
        long zipBytes = totalBytes(archives);
        Map<BackupId, GitSnapshot> gitSnapshots = new HashMap<>();
        for (GitSnapshot snapshot : AsyncTasks.await(git.listSnapshots(Optional.of(worldId)))) {
            gitSnapshots.put(snapshot.backupId(), snapshot);
        }
        long gitBytes = repositoryBytes(worldId);
        boolean unmetered = records.stream()
                .flatMap(record -> record.result().destinations().stream())
                .anyMatch(destination -> destination.ownership() == ArtifactOwnership.EXTERNAL
                        || destination.syncStatus() == SyncStatus.SYNCED);
        String fingerprint = fingerprint(world, records, zipArchives, gitSnapshots, gitBytes, zipBytes);
        return new Snapshot(world, records, zipStore, zipArchives, gitSnapshots, gitBytes, zipBytes, unmetered,
                fingerprint);
    }

    StorageOverview build(Snapshot snapshot) {
        StorageForecast forecast = forecast(snapshot.world(), snapshot.totalBytes());
        return new StorageOverview(
                snapshot.world().storagePolicy(),
                snapshot.gitBytes(),
                snapshot.zipBytes(),
                snapshot.unmeteredStoragePresent(),
                forecast,
                reviewRecommended(forecast));
    }

    // The world list asks this for every world at once, so it must not read the catalog or start Git.
    boolean reviewRecommended(WorldConfig world) throws IOException {
        long zipBytes = totalBytes(zipStores.store(world.worldId()).listSizes(world.worldId()));
        return reviewRecommended(forecast(world, Math.addExact(repositoryBytes(world.worldId()), zipBytes)));
    }

    private static boolean reviewRecommended(StorageForecast forecast) {
        return forecast.state() == StorageForecast.State.REACHED
                || forecast.daysRemaining().stream().anyMatch(days -> days <= REVIEW_WINDOW_DAYS);
    }

    private StorageForecast forecast(WorldConfig world, long totalBytes) {
        Instant now = clock.instant();
        List<StorageForecast.Sample> samples = new ArrayList<>();
        try {
            samples.addAll(history.load(world.worldId()));
        } catch (IOException damaged) {
            LOGGER.warn("The storage history of world {} could not be read: {}", world.worldId(),
                    SafeText.from(damaged, "it is damaged", 512));
        }
        samples.add(new StorageForecast.Sample(now, totalBytes));
        return StorageForecast.of(world.storagePolicy(), totalBytes, now, samples);
    }

    void recordSample(WorldId worldId, long totalBytes) {
        Optional<WorldConfig> world = world(worldId);
        if (world.isEmpty() || !world.get().storagePolicy().budgetEnabled()) {
            return;
        }
        try {
            history.record(worldId, new StorageForecast.Sample(clock.instant(), totalBytes), zoneId);
        } catch (IOException failure) {
            LOGGER.warn("The storage history of world {} could not be saved: {}", worldId,
                    SafeText.from(failure, "it cannot be written", 512));
        }
    }

    private static long totalBytes(List<ZipArchiveSize> archives) {
        return archives.stream().mapToLong(ZipArchiveSize::bytes).reduce(0, Math::addExact);
    }

    long repositoryBytes(WorldId worldId) throws IOException {
        Path root = git.repositoryFor(worldId);
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The Git repository " + root + " is not a folder");
        }
        long[] total = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (attributes.isSymbolicLink()) {
                    throw new IOException("The Git repository " + root + " contains a link: " + file);
                }
                total[0] = Math.addExact(total[0], attributes.isRegularFile() ? attributes.size() : 0);
                return FileVisitResult.CONTINUE;
            }

            // This walk takes no lock, so a delete or cleanup may remove files and folders under it.
            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                if (failure instanceof NoSuchFileException && Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                    return FileVisitResult.CONTINUE;
                }
                throw failure;
            }
        });
        return total[0];
    }

    private static String fingerprint(
            WorldConfig world,
            List<BackupRecord> records,
            Map<BackupId, ZipArchiveSize> zipArchives,
            Map<BackupId, GitSnapshot> gitSnapshots,
            long gitBytes,
            long zipBytes) {
        MessageDigest digest = Digests.sha256();
        update(digest, world.storagePolicy().toString());
        update(digest, Long.toString(gitBytes));
        update(digest, Long.toString(zipBytes));
        records.forEach(record -> update(digest, record.toString()));
        zipArchives.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            update(digest, entry.getKey().toString());
            update(digest, entry.getValue().archivePath().getFileName().toString());
        });
        gitSnapshots.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            update(digest, entry.getKey().toString());
            update(digest, entry.getValue().commitId());
        });
        return Digests.hex(digest.digest());
    }

    private static void update(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }
}
