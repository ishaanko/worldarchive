package dev.ishaanko.worldarchive.importing;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.catalog.CatalogMergeResult;
import dev.ishaanko.worldarchive.catalog.CatalogMergeStatus;
import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.model.ArtifactOwnership;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitSnapshot;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.zip.ZipArchiveSize;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupArtifact;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStore;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStoreResolver;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import dev.ishaanko.worldarchive.support.ParallelWork;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// Never open a listed archive: in a OneDrive or similar synced folder, opening a file can download it.
final class LocalBackupScan {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final String REPOSITORY_SUFFIX = ".git";

    private final BackupCatalog catalog;
    private final FileBackupDeletionRegistry deletions;
    private final FileImportSourceRegistry sources;
    private final WorldGitSnapshotStore git;
    private final ZipBackupStoreResolver zipStores;
    private final Supplier<Set<WorldId>> configuredWorlds;

    LocalBackupScan(
            BackupCatalog catalog,
            FileBackupDeletionRegistry deletions,
            FileImportSourceRegistry sources,
            WorldGitSnapshotStore git,
            ZipBackupStoreResolver zipStores,
            Supplier<Set<WorldId>> configuredWorlds) {
        this.catalog = catalog;
        this.deletions = deletions;
        this.sources = sources;
        this.git = git;
        this.zipStores = zipStores;
        this.configuredWorlds = configuredWorlds;
    }

    Found scan() throws Exception {
        List<BackupRecord> listed = catalog.listAll();
        Found found = new Found(listed, deletions.marked());
        // A missing folder, such as on a drive that is away, may also hold files of deleted backups. The store follows
        // a linked ZIP folder, but a repository must be an ordinary folder.
        boolean folderMissing = listed.stream()
                .flatMap(record -> record.result().destinations().stream()
                        .filter(copy -> copy.isDurable() && copy.ownership() != ArtifactOwnership.EXTERNAL)
                        .map(copy -> Map.entry(copy.destination(), record.manifest().worldId())))
                .distinct()
                .anyMatch(folder -> !switch (folder.getKey()) {
                    case GIT -> Files.isDirectory(git.repositoryFor(folder.getValue()), LinkOption.NOFOLLOW_LINKS);
                    case ZIP -> Files.isDirectory(
                            zipStores.store(folder.getValue()).root().resolve(folder.getValue().toString()));
                });
        if (folderMissing) {
            found.incomplete();
        }
        Set<WorldId> worlds = new HashSet<>(configuredWorlds.get());
        listed.forEach(record -> worlds.add(record.manifest().worldId()));
        worlds.addAll(scanGit(found, catalog.lostRecords()));
        scanZip(found, worlds);
        return found;
    }

    // Run inside the world's gate, so a copy that a delete or cleanup removed after the scan is not listed again.
    List<BackupRecord> stillStored(WorldId worldId, List<BackupRecord> records) throws Exception {
        boolean anyGit = records.stream().anyMatch(record -> record.result().destination(DestinationType.GIT).isPresent());
        Set<String> refs = anyGit
                ? AsyncTasks.await(git.listSnapshots(Optional.of(worldId))).stream()
                        .map(GitSnapshot::refName)
                        .collect(Collectors.toSet())
                : Set.of();
        Path zipRoot = zipStores.store(worldId).root();
        List<BackupRecord> kept = new ArrayList<>();
        for (BackupRecord record : records) {
            List<DestinationResult> copies = record.result().destinations().stream()
                    .filter(copy -> switch (copy.destination()) {
                        case GIT -> refs.contains(copy.artifactId().orElseThrow());
                        case ZIP -> Files.isRegularFile(
                                zipRoot.resolve(copy.artifactId().orElseThrow()), LinkOption.NOFOLLOW_LINKS);
                    })
                    .toList();
            if (!copies.isEmpty()) {
                kept.add(record.withDestinations(copies));
            }
        }
        return kept;
    }

    private Set<WorldId> scanGit(Found found, boolean askRemotes) throws Exception {
        if (!git.rootListable()) {
            found.incomplete();
        }
        Set<WorldId> worlds;
        try {
            worlds = gitWorlds();
        } catch (IOException failure) {
            found.unreadable("the Git folder " + git.repositoryRoot(), failure);
            return Set.of();
        }
        Map<WorldId, CompletionStage<List<GitSnapshot>>> listings = new ConcurrentHashMap<>();
        ParallelWork.<WorldId, Exception>forEach(worlds, ParallelWork.CPU_WORKERS, world -> {
            CompletionStage<List<GitSnapshot>> listing = git.listSnapshots(Optional.of(world));
            listings.put(world, listing);
            // Waits without failing, so one unreadable repository does not stop the others. The loop below reports it.
            AsyncTasks.await(listing.handle((_, _) -> null));
        });
        for (WorldId world : worlds) {
            List<GitSnapshot> unlisted;
            try {
                unlisted = unlisted(found, AsyncTasks.await(listings.get(world)));
                if (!unlisted.isEmpty()) {
                    // A conversion or a deletion may have moved the refs while the scan was busy with other worlds.
                    unlisted = unlisted(found, AsyncTasks.await(git.listSnapshots(Optional.of(world))));
                }
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception failure) {
                found.unreadable("the Git repository " + git.repositoryFor(world), failure);
                continue;
            }
            if (!unlisted.isEmpty()) {
                discoverGit(found, world, unlisted, askRemotes ? remoteCommits(world) : Map.of());
            }
        }
        return worlds;
    }

    private static List<GitSnapshot> unlisted(Found found, List<GitSnapshot> snapshots) {
        return snapshots.stream()
                .filter(snapshot -> found.unlisted(snapshot.backupId(), DestinationType.GIT, snapshot.refName()))
                .toList();
    }

    private Map<BackupId, String> remoteCommits(WorldId world) throws InterruptedException {
        if (!git.remoteConfigured(world)) {
            return Map.of();
        }
        try {
            return AsyncTasks.await(git.remoteSnapshotCommits(world));
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception unreachable) {
            LOGGER.warn("Stored backups: the Git remote of world {} could not tell which backups it holds: {}",
                    world, SafeText.from(unreachable, "it cannot be reached", 512));
            return Map.of();
        }
    }

    private void discoverGit(Found found, WorldId world, List<GitSnapshot> unlisted, Map<BackupId, String> onRemote)
            throws InterruptedException {
        Map<BackupId, BackupManifest> manifests;
        List<ImportSource> imports;
        try {
            manifests = AsyncTasks.await(git.readManifests(world, unlisted));
            imports = sources.list();
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            found.issue("the Git snapshots of world " + world, failure);
            return;
        }
        for (GitSnapshot snapshot : unlisted) {
            BackupManifest manifest = manifests.get(snapshot.backupId());
            if (manifest == null || !manifest.worldId().equals(world)) {
                found.issue(snapshot.refName(), new IOException("Its manifest is missing or does not match"));
            } else {
                found.discover(record(manifest, gitCopy(snapshot, imports, git.remoteConfigured(world), onRemote)));
            }
        }
    }

    private static DestinationResult gitCopy(
            GitSnapshot snapshot,
            List<ImportSource> imports,
            boolean remote,
            Map<BackupId, String> onRemote) {
        for (ImportSource source : imports) {
            boolean boundHere = source.mode() != ImportSource.Mode.ZIP_LINK && source.artifact(snapshot.backupId())
                    .filter(binding -> binding.worldId().equals(snapshot.worldId())
                            && binding.fingerprint().equals(snapshot.commitId()))
                    .isPresent();
            if (boundHere) {
                return source.mode() == ImportSource.Mode.GIT_FULL_DOWNLOAD
                        ? DestinationResult.importedSuccess(DestinationType.GIT, snapshot.refName(), source.id(),
                                VerificationStatus.NOT_VERIFIED, SyncStatus.SYNCED)
                        : DestinationResult.externalSuccess(DestinationType.GIT, snapshot.refName(), source.id(),
                                VerificationStatus.NOT_VERIFIED, SyncStatus.SYNCED);
            }
        }
        DestinationResult own = DestinationResult.success(DestinationType.GIT, snapshot.refName());
        if (!remote) {
            return own;
        }
        return own.withSync(snapshot.commitId().equals(onRemote.get(snapshot.backupId()))
                ? SyncStatus.SYNCED
                : SyncStatus.NOT_SYNCED);
    }

    // Only the folder a world uses now counts: the catalog names an archive by world and file name.
    private void scanZip(Found found, Set<WorldId> worlds) {
        Map<Path, ZipBackupStore> stores = new LinkedHashMap<>();
        ZipBackupStore defaultStore = zipStores.defaultStore();
        stores.put(defaultStore.root(), defaultStore);
        for (WorldId world : worlds) {
            ZipBackupStore store = zipStores.store(world);
            stores.putIfAbsent(store.root(), store);
        }
        stores.values().forEach(store -> scanZipFolder(found, store));
    }

    private void scanZipFolder(Found found, ZipBackupStore store) {
        if (!store.rootListable()) {
            found.incomplete();
        }
        Set<WorldId> worlds;
        try {
            worlds = worldFolders(store.root());
        } catch (IOException failure) {
            found.unreadable("the ZIP folder " + store.root(), failure);
            return;
        }
        for (WorldId world : worlds) {
            if (!zipStores.store(world).root().equals(store.root())) {
                continue;
            }
            List<ZipArchiveSize> unlisted = new ArrayList<>();
            try {
                for (ZipArchiveSize archive : store.listSizes(world)) {
                    if (found.unlisted(archive.backupId(), DestinationType.ZIP, artifactId(world, archive))) {
                        unlisted.add(archive);
                    }
                }
            } catch (IOException failure) {
                found.unreadable("the ZIP folder " + store.root().resolve(world.toString()), failure);
                continue;
            }
            discoverZip(found, store, world, unlisted);
        }
    }

    private static void discoverZip(Found found, ZipBackupStore store, WorldId world, List<ZipArchiveSize> unlisted) {
        for (ZipArchiveSize archive : unlisted) {
            String artifactId = artifactId(world, archive);
            Optional<ZipBackupArtifact> artifact;
            try {
                artifact = store.readArchive(archive.archivePath());
            } catch (IOException failure) {
                found.issue(artifactId, failure);
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                continue;
            }
            artifact.ifPresentOrElse(
                    read -> found.discover(record(read.manifest(), DestinationResult.success(DestinationType.ZIP, artifactId))),
                    () -> found.issue(artifactId, new IOException("It cannot be read; Verify says why")));
        }
    }

    private static String artifactId(WorldId world, ZipArchiveSize archive) {
        return world + "/" + archive.archivePath().getFileName();
    }

    private Set<WorldId> gitWorlds() throws IOException {
        return worldsIn(git.repositoryRoot(), folder -> {
            String name = folder.getFileName().toString();
            return name.endsWith(REPOSITORY_SUFFIX)
                    ? parseWorld(name.substring(0, name.length() - REPOSITORY_SUFFIX.length()))
                            .filter(world -> git.repositoryFor(world).equals(folder))
                    : Optional.empty();
        });
    }

    private static Set<WorldId> worldFolders(Path root) throws IOException {
        return worldsIn(root, entry -> Files.isDirectory(entry)
                ? parseWorld(entry.getFileName().toString())
                : Optional.empty());
    }

    private static Set<WorldId> worldsIn(Path root, Function<Path, Optional<WorldId>> worldOf) throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return Set.of();
        }
        try (Stream<Path> entries = Files.list(root)) {
            return entries.map(worldOf).flatMap(Optional::stream).collect(Collectors.toSet());
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    private static Optional<WorldId> parseWorld(String name) {
        try {
            return Optional.of(WorldId.parse(name));
        } catch (IllegalArgumentException notAWorld) {
            return Optional.empty();
        }
    }

    static BackupRecord record(BackupManifest manifest, DestinationResult copy) {
        return new BackupRecord(manifest, new BackupResult(
                manifest.backupId(), manifest.worldId(), List.of(copy), manifest.createdAt()));
    }

    static final class Found {
        private final Map<BackupId, BackupRecord> catalog;
        private final Set<BackupId> deleted;
        private final Set<BackupId> stored = new HashSet<>();
        private final Set<BackupId> listedFound = new HashSet<>();
        private final Map<BackupId, BackupRecord> discovered = new LinkedHashMap<>();
        private int issues;
        private boolean complete = true;

        private Found(List<BackupRecord> catalog, Set<BackupId> deleted) {
            this.catalog = catalog.stream().collect(Collectors.toMap(
                    record -> record.manifest().backupId(), Function.identity(), (first, _) -> first));
            this.deleted = deleted;
        }

        List<BackupRecord> listed() {
            return listedFound.stream()
                    .filter(backupId -> !discovered.containsKey(backupId))
                    .map(catalog::get)
                    .toList();
        }

        List<BackupRecord> discovered() {
            return List.copyOf(discovered.values());
        }

        Set<BackupId> backupIds() {
            return Stream.concat(listed().stream(), discovered().stream())
                    .map(record -> record.manifest().backupId())
                    .collect(Collectors.toUnmodifiableSet());
        }

        Set<BackupId> stored() {
            return stored;
        }

        int issues() {
            return issues;
        }

        boolean complete() {
            return complete;
        }

        private boolean unlisted(BackupId backupId, DestinationType type, String artifactId) {
            stored.add(backupId);
            if (deleted.contains(backupId)) {
                return false;
            }
            boolean listed = Optional.ofNullable(catalog.get(backupId))
                    .flatMap(record -> record.result().destination(type))
                    .flatMap(DestinationResult::artifactId)
                    .filter(artifactId::equals)
                    .isPresent();
            if (listed) {
                listedFound.add(backupId);
            }
            return !listed;
        }

        private void discover(BackupRecord record) {
            BackupId backupId = record.manifest().backupId();
            CatalogMergeResult merged = CatalogMergeResult.merge(Optional.ofNullable(discovered.get(backupId)), record);
            if (merged.status() == CatalogMergeStatus.CONFLICT) {
                issue("backup " + backupId, new IOException("Its Git and ZIP copies describe different backups"));
            } else {
                discovered.put(backupId, merged.record());
            }
        }

        private void issue(String what, Exception failure) {
            issues++;
            LOGGER.warn("Stored backups: {} was left out: {}", what, SafeText.from(failure, "it cannot be read", 512));
        }

        private void unreadable(String what, Exception failure) {
            complete = false;
            issue(what, failure);
        }

        private void incomplete() {
            complete = false;
        }
    }
}
