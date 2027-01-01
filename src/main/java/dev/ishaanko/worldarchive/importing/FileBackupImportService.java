package dev.ishaanko.worldarchive.importing;

import dev.ishaanko.worldarchive.catalog.BackupCatalog;
import dev.ishaanko.worldarchive.catalog.CatalogMergeResult;
import dev.ishaanko.worldarchive.catalog.CatalogMergeStatus;
import dev.ishaanko.worldarchive.catalog.FileBackupDeletionRegistry;
import dev.ishaanko.worldarchive.config.RemoteUrlPolicy;
import dev.ishaanko.worldarchive.core.WorldOperationGate;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ImportSourceId;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitImportCandidate;
import dev.ishaanko.worldarchive.storage.git.GitImportInstallStatus;
import dev.ishaanko.worldarchive.storage.git.GitPreparedImport;
import dev.ishaanko.worldarchive.storage.git.GitSnapshot;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupArtifact;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStore;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStoreResolver;
import dev.ishaanko.worldarchive.storage.zip.ZipImportCandidate;
import dev.ishaanko.worldarchive.storage.zip.ZipImportScan;
import dev.ishaanko.worldarchive.storage.zip.ZipImportScanner;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FileBackupImportService implements BackupImportService, AutoCloseable {
    static final Duration PREVIEW_LIFETIME = Duration.ofMinutes(15);

    private static final int MAXIMUM_PREPARED_PREVIEWS = 16;
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");

    private final BackupCatalog catalog;
    private final FileImportSourceRegistry sources;
    private final FileBackupDeletionRegistry deletions;
    private final WorldGitSnapshotStore git;
    private final ZipBackupStoreResolver zipStores;
    private final LocalBackupScan localScan;
    private final WorldOperationGate operationGate;
    private final Executor executor;
    private final Clock clock;

    // Guarded by this; oldest first.
    private final Map<UUID, Prepared> prepared = new LinkedHashMap<>();

    public FileBackupImportService(
            BackupCatalog catalog,
            FileImportSourceRegistry sources,
            FileBackupDeletionRegistry deletions,
            WorldGitSnapshotStore git,
            ZipBackupStoreResolver zipStores,
            Supplier<Set<WorldId>> configuredWorlds,
            WorldOperationGate operationGate,
            Executor executor,
            Clock clock) {
        this.catalog = catalog;
        this.sources = sources;
        this.deletions = deletions;
        this.git = git;
        this.zipStores = zipStores;
        this.operationGate = operationGate;
        this.executor = executor;
        this.clock = clock;
        this.localScan = new LocalBackupScan(catalog, deletions, sources, git, zipStores, configuredWorlds);
    }

    @Override
    public CompletionStage<ImportPreview> previewZip(Path folder) {
        Path selected = folder.toAbsolutePath().normalize();
        return AsyncTasks.supplyChecked(executor, () -> {
            ZipImportScan scan = new ZipImportScanner().scan(selected);
            List<BackupRecord> records = scan.candidates().stream()
                    .map(candidate -> LocalBackupScan.record(candidate.manifest(), zipCopy(
                            candidate.manifest().worldId() + "/" + ZipBackupStore.archiveFilename(candidate.manifest()))))
                    .toList();
            return retain(ImportPreview.Kind.ZIP, previewItems(records),
                    scan.issues().stream().map(issue -> issue.path() + ": " + issue.message()).toList(),
                    chosen -> executeZip(scan, chosen), () -> {
                    });
        });
    }

    @Override
    public CompletionStage<ImportPreview> previewGit(String remote) {
        return git.prepareImport(remote).thenCompose(fetched -> git.differingImports(fetched.candidates())
                // The import compares the commits again and reports a repository that it cannot read.
                .exceptionally(_ -> Set.of())
                .thenApply(differing -> previewFetched(fetched, differing)));
    }

    private ImportPreview previewFetched(GitPreparedImport fetched, Set<BackupId> differing) {
        try {
            ImportSourceId sourceId = gitSourceId(fetched.remote());
            List<BackupRecord> records = fetched.candidates().stream()
                    .map(candidate -> LocalBackupScan.record(
                            candidate.manifest(), importedGitCopy(candidate, sourceId)))
                    .toList();
            List<ImportPreviewItem> items = previewItems(records).stream()
                    .map(item -> differing.contains(item.manifest().backupId())
                            ? new ImportPreviewItem(item.manifest(), ImportDisposition.CONFLICT)
                            : item)
                    .toList();
            return retain(ImportPreview.Kind.GIT, items,
                    fetched.issues().stream().map(issue -> issue.location() + ": " + issue.message()).toList(),
                    chosen -> executeGit(fetched, chosen), fetched::close);
        } catch (IOException | RuntimeException exception) {
            fetched.close();
            throw new CompletionException(exception);
        }
    }

    @Override
    public CompletionStage<ImportPreview> previewLocal() {
        return AsyncTasks.supplyChecked(executor, () -> {
            LocalBackupScan.Found found = localScan.scan();
            List<ImportPreviewItem> items = new ArrayList<>();
            found.listed().forEach(record -> items.add(previewItem(record, CatalogMergeStatus.UNCHANGED)));
            items.addAll(previewItems(found.discovered()));
            return retain(ImportPreview.Kind.LOCAL_REBUILD, items,
                    Collections.nCopies(found.issues(), "A stored backup could not be read; the game log says why"),
                    chosen -> executeLocal(found, chosen), () -> {
                    });
        });
    }

    @Override
    public CompletionStage<ImportSummary> execute(UUID token, Set<BackupId> selected) {
        Set<BackupId> chosen = Set.copyOf(selected);
        Prepared plan = take(token);
        if (plan == null) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("Import preview is missing, expired, or already used"));
        }
        Executor releasingIfRejected = work -> {
            try {
                executor.execute(work);
            } catch (RejectedExecutionException exception) {
                plan.release().run();
                throw exception;
            }
        };
        return AsyncTasks.supplyChecked(releasingIfRejected, () -> {
            try {
                if (!plan.backupIds().containsAll(chosen)) {
                    throw new IllegalArgumentException("Selected backups are not part of this preview");
                }
                return plan.execution().run(chosen);
            } finally {
                plan.release().run();
            }
        });
    }

    @Override
    public CompletionStage<Void> discard(UUID token) {
        Prepared plan = take(token);
        if (plan != null) {
            plan.release().run();
        }
        return CompletableFuture.completedFuture(null);
    }

    public CompletionStage<ImportSummary> rebuildLocal() {
        return AsyncTasks.supplyChecked(executor, () -> {
            LocalBackupScan.Found found = localScan.scan();
            ImportSummary summary = executeLocal(found, found.backupIds());
            if (found.complete()) {
                deletions.unmarkAllExcept(found.stored());
            }
            return summary;
        });
    }

    @Override
    public synchronized void close() {
        prepared.values().forEach(plan -> plan.release().run());
        prepared.clear();
    }

    private synchronized ImportPreview retain(
            ImportPreview.Kind kind,
            List<ImportPreviewItem> items,
            List<String> issues,
            Execution execution,
            Runnable release) {
        expirePrepared();
        ImportPreview preview = new ImportPreview(UUID.randomUUID(), kind, items, issues);
        Set<BackupId> backupIds = items.stream().map(item -> item.manifest().backupId()).collect(Collectors.toSet());
        prepared.put(preview.token(),
                new Prepared(backupIds, execution, release, clock.instant().plus(PREVIEW_LIFETIME)));
        while (prepared.size() > MAXIMUM_PREPARED_PREVIEWS) {
            prepared.remove(prepared.keySet().iterator().next()).release().run();
        }
        return preview;
    }

    private synchronized Prepared take(UUID token) {
        expirePrepared();
        return prepared.remove(token);
    }

    private synchronized void expirePrepared() {
        Instant now = clock.instant();
        prepared.values().removeIf(plan -> {
            boolean expired = !now.isBefore(plan.expiresAt());
            if (expired) {
                plan.release().run();
            }
            return expired;
        });
    }

    private List<ImportPreviewItem> previewItems(List<BackupRecord> records) throws IOException {
        Map<BackupId, BackupRecord> listed = catalog.listAll().stream()
                .collect(Collectors.toMap(record -> record.manifest().backupId(), Function.identity()));
        return records.stream()
                .map(record -> previewItem(record, CatalogMergeResult.merge(
                        Optional.ofNullable(listed.get(record.manifest().backupId())), record).status()))
                .toList();
    }

    private static ImportPreviewItem previewItem(BackupRecord record, CatalogMergeStatus status) {
        return new ImportPreviewItem(record.manifest(), switch (status) {
            case ADDED -> ImportDisposition.ADD;
            case MERGED -> ImportDisposition.MERGE;
            case UNCHANGED -> ImportDisposition.UNCHANGED;
            case CONFLICT -> ImportDisposition.CONFLICT;
        });
    }

    private ImportSummary executeZip(ZipImportScan scan, Set<BackupId> selected) throws Exception {
        int issues = scan.issues().size();
        List<BackupRecord> imported = new ArrayList<>();
        for (ZipImportCandidate candidate : scan.candidates()) {
            if (!selected.contains(candidate.manifest().backupId())) {
                continue;
            }
            try {
                ZipBackupArtifact artifact = zipStores.store(candidate.manifest().worldId()).importCopy(candidate);
                imported.add(LocalBackupScan.record(candidate.manifest(), zipCopy(artifact.artifactId())));
            } catch (IOException failure) {
                issues++;
                LOGGER.warn("The ZIP import left out {}: {}", candidate.archivePath(),
                        SafeText.from(failure, "it could not be copied", 512));
            }
        }
        deletions.unmark(idsOf(imported));
        return summary(mergeByWorld(imported, (_, records) -> records), issues, Map.of());
    }

    private ImportSummary executeGit(GitPreparedImport fetched, Set<BackupId> selected) throws Exception {
        List<GitImportCandidate> candidates = fetched.candidates().stream()
                .filter(candidate -> selected.contains(candidate.manifest().backupId()))
                .toList();
        Map<BackupId, GitImportInstallStatus> installs = AsyncTasks.await(git.installImport(fetched, candidates));
        int issues = fetched.issues().size();
        ImportSourceId sourceId = gitSourceId(fetched.remote());
        Map<BackupId, ImportSource.Binding> bindings = new LinkedHashMap<>();
        List<BackupRecord> installed = new ArrayList<>();
        List<CatalogMergeStatus> statuses = new ArrayList<>();
        for (GitImportCandidate candidate : candidates) {
            BackupId backupId = candidate.manifest().backupId();
            GitImportInstallStatus status = installs.getOrDefault(backupId, GitImportInstallStatus.FAILED);
            if (status == GitImportInstallStatus.CONFLICT) {
                statuses.add(CatalogMergeStatus.CONFLICT);
            } else if (status == GitImportInstallStatus.FAILED) {
                issues++;
            } else {
                bindings.put(backupId, new ImportSource.Binding(
                        candidate.manifest().worldId(), backupId, candidate.sourceRef(), candidate.commitId()));
                installed.add(LocalBackupScan.record(candidate.manifest(), importedGitCopy(candidate, sourceId)));
            }
        }
        if (!bindings.isEmpty()) {
            sources.put(ImportSource.git(sourceId, fetched.remote(), bindings));
        }
        deletions.unmark(idsOf(installed));
        statuses.addAll(mergeByWorld(installed, (_, records) -> records));
        Map<WorldId, String> connections = new LinkedHashMap<>();
        if (connectableRemote(fetched.remote())) {
            installed.forEach(record -> connections.putIfAbsent(record.manifest().worldId(), fetched.remote()));
        }
        return summary(statuses, issues, connections);
    }

    private ImportSummary executeLocal(LocalBackupScan.Found found, Set<BackupId> selected) throws Exception {
        List<BackupRecord> discovered = found.discovered().stream()
                .filter(record -> selected.contains(record.manifest().backupId()))
                .toList();
        List<CatalogMergeStatus> statuses = new ArrayList<>(mergeByWorld(discovered, localScan::stillStored));
        found.listed().stream()
                .filter(record -> selected.contains(record.manifest().backupId()))
                .forEach(_ -> statuses.add(CatalogMergeStatus.UNCHANGED));
        return summary(statuses, found.issues(), Map.of());
    }

    private List<CatalogMergeStatus> mergeByWorld(Collection<BackupRecord> records, WorldFilter filter)
            throws Exception {
        Map<WorldId, List<BackupRecord>> byWorld = records.stream().collect(Collectors.groupingBy(
                record -> record.manifest().worldId(), LinkedHashMap::new, Collectors.toList()));
        List<CatalogMergeStatus> statuses = new ArrayList<>();
        for (Map.Entry<WorldId, List<BackupRecord>> world : byWorld.entrySet()) {
            try (WorldOperationGate.Permit _ = operationGate.enter(world.getKey())) {
                catalog.mergeAll(filter.keep(world.getKey(), world.getValue())).values()
                        .forEach(result -> statuses.add(result.status()));
            }
        }
        return statuses;
    }

    private static ImportSummary summary(
            List<CatalogMergeStatus> statuses,
            int issues,
            Map<WorldId, String> connections) {
        return new ImportSummary(
                Collections.frequency(statuses, CatalogMergeStatus.ADDED),
                Collections.frequency(statuses, CatalogMergeStatus.MERGED),
                Collections.frequency(statuses, CatalogMergeStatus.UNCHANGED),
                Collections.frequency(statuses, CatalogMergeStatus.CONFLICT),
                issues,
                connections);
    }

    private static boolean connectableRemote(String remote) {
        try {
            RemoteUrlPolicy.validateConfiguredPlain(remote);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static DestinationResult zipCopy(String artifactId) {
        return DestinationResult.success(DestinationType.ZIP, artifactId).withVerification(VerificationStatus.VERIFIED);
    }

    private static DestinationResult importedGitCopy(GitImportCandidate candidate, ImportSourceId sourceId) {
        return DestinationResult.importedSuccess(
                DestinationType.GIT,
                GitSnapshot.refName(candidate.manifest().worldId(), candidate.manifest().backupId()),
                sourceId,
                VerificationStatus.VERIFIED,
                SyncStatus.SYNCED);
    }

    private static List<BackupId> idsOf(List<BackupRecord> records) {
        return records.stream().map(record -> record.manifest().backupId()).toList();
    }

    // Persisted identity: older versions derived it with this prefix, so their sources merge instead of duplicating.
    private static ImportSourceId gitSourceId(String remote) {
        return ImportSourceId.derived("FULL_DOWNLOAD\0" + remote);
    }

    @FunctionalInterface
    private interface WorldFilter {
        List<BackupRecord> keep(WorldId worldId, List<BackupRecord> records) throws Exception;
    }

    @FunctionalInterface
    private interface Execution {
        ImportSummary run(Set<BackupId> selected) throws Exception;
    }

    private record Prepared(Set<BackupId> backupIds, Execution execution, Runnable release, Instant expiresAt) {
    }
}
