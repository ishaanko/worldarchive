package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.config.RemoteUrlPolicy;
import dev.ishaanko.worldarchive.core.BackupBackend;
import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class WorldGitSnapshotStore implements BackupBackend {
    private static final String REPOSITORY_SUFFIX = ".git";
    private final GitBackendSettings settings;
    private final Map<WorldId, String> worldRemoteUrls;
    private final GitCommandRunner runner;
    private final ExecutorService executor;
    private final ConcurrentMap<WorldId, GitWorldRepository> worlds = new ConcurrentHashMap<>();
    private final AtomicReference<GitToolHealth> workingTools = new AtomicReference<>();

    public WorldGitSnapshotStore(GitBackendSettings settings, Map<WorldId, String> worldRemoteUrls,
            GitCommandRunner runner, ExecutorService executor) {
        this.settings = settings;
        this.worldRemoteUrls = Map.copyOf(worldRemoteUrls);
        this.runner = runner;
        this.executor = executor;
    }

    @Override
    public DestinationType destinationType() {
        return DestinationType.GIT;
    }

    public CompletionStage<GitToolHealth> probeTools() {
        return submit(this::checkTools);
    }

    @Override
    public DestinationResult createBackup(BackupCapture capture, ProgressListener progressListener)
            throws InterruptedException {
        if (!settings.enabled()) {
            return DestinationResult.skipped(DestinationType.GIT, "Git backups are turned off");
        }
        GitToolHealth tools = workingTools.get() != null ? workingTools.get() : checkTools();
        if (!tools.available()) {
            return DestinationResult.failed(DestinationType.GIT, tools.summary());
        }
        return world(capture.manifest().worldId()).createBackup(capture, progressListener);
    }

    public CompletionStage<List<GitSnapshot>> listSnapshots(Optional<WorldId> worldId) {
        return submit(() -> {
            List<GitSnapshot> snapshots = new ArrayList<>();
            for (WorldId world : worldId.isPresent() ? Set.of(worldId.get()) : discoverWorlds()) {
                snapshots.addAll(world(world).snapshots());
            }
            snapshots.sort(Comparator.comparing(GitSnapshot::committedAt).reversed());
            return List.copyOf(snapshots);
        });
    }

    public CompletionStage<Map<BackupId, BackupManifest>> readManifests(WorldId worldId,
            Collection<GitSnapshot> snapshots) {
        List<GitSnapshot> requested = List.copyOf(snapshots);
        return submit(() -> {
            GitWorldRepository world = world(worldId);
            return world.locked(() -> world.reader().manifests(requested));
        });
    }

    public CompletionStage<GitVerification> verifyRestorableSnapshot(WorldId worldId, BackupId backupId,
            BackupManifest expectedManifest) {
        return submit(() -> world(worldId).verifyRestorable(backupId, expectedManifest));
    }

    public CompletionStage<GitVerification> verifyCurrentSnapshot(WorldId worldId, BackupId backupId) {
        return submit(() -> world(worldId).verifyLocal(backupId));
    }

    public CompletionStage<Path> restoreSnapshot(WorldId worldId, BackupId backupId, BackupManifest expectedManifest,
            Path emptyStaging) {
        Path staging = emptyStaging.toAbsolutePath().normalize();
        if (staging.startsWith(settings.repository()) || settings.repository().startsWith(staging)) {
            return CompletableFuture.failedFuture(
                    new GitStorageException("A restore folder must be outside the Git storage folder"));
        }
        return submit(() -> {
            world(worldId).restore(backupId, expectedManifest, staging);
            return staging;
        });
    }

    public CompletionStage<Map<BackupId, GitDeletion>> deleteSnapshots(WorldId worldId, Set<BackupId> backupIds) {
        Set<BackupId> requested = Set.copyOf(backupIds);
        return submit(() -> world(worldId).delete(requested));
    }

    public CompletionStage<Boolean> deleteLocalSnapshot(WorldId worldId, BackupId backupId) {
        return submit(() -> world(worldId).deleteLocal(backupId));
    }

    /** Reads this computer's copy in full; fails with the reason when it cannot give the backup back. */
    public CompletionStage<GitProvenCopy> proveLocalCopy(BackupManifest backup) {
        return submit(() -> world(backup.worldId()).proveLocal(backup));
    }

    /** Whether the remote alone could give these backups back. What this downloads stays until a compaction. */
    public CompletionStage<GitRemoteProofResult> proveRemoteCopies(WorldId worldId, List<BackupManifest> backups) {
        List<BackupManifest> requested = List.copyOf(backups);
        return submit(() -> world(worldId).proveRemote(requested));
    }

    /** The proven copies that are not whole any more, without reading them again. */
    public CompletionStage<Set<BackupId>> changedLocalCopies(WorldId worldId, Map<BackupId, GitProvenCopy> copies) {
        return submit(() -> world(worldId).changedLocally(copies));
    }

    /** Why the remote cannot be relied on for some of these copies. Sends it what it lost since the proof. */
    public CompletionStage<Map<BackupId, String>> confirmRemoteCopies(WorldId worldId,
            Map<BackupId, GitProvenCopy> copies) {
        return submit(() -> world(worldId).confirmRemote(copies));
    }

    public CompletionStage<Map<BackupId, String>> remoteSnapshotCommits(WorldId worldId) {
        return submit(() -> world(worldId).remoteCommits());
    }

    /** On this thread and also after an interrupt, because a game that closes takes no new work. */
    public void compactNow(WorldId worldId) throws IOException, GitStorageException {
        GitRepository.uninterruptibly(() -> {
            world(worldId).compact();
            return null;
        });
    }

    public CompletionStage<GitVerification> hydrateExternalSnapshot(WorldId worldId, BackupId backupId,
            BackupManifest expectedManifest, String expectedCommit, String remoteUrl) {
        return submit(() -> world(worldId)
                .hydrate(backupId, expectedManifest, expectedCommit, RemoteUrlPolicy.validatePlain(remoteUrl)));
    }

    /** Only with {@code signIn}, which takes progress messages, may Git open its sign-in window. */
    public CompletionStage<DestinationResult> syncSnapshot(WorldId worldId, BackupId backupId,
            Optional<Consumer<String>> signIn) {
        return submit(() -> world(worldId).sync(backupId, signIn));
    }

    /** Only for a world with a remote. */
    public CompletionStage<GitGroupSync> syncSnapshots(WorldId worldId, List<BackupId> backupIds) {
        List<BackupId> requested = List.copyOf(backupIds);
        return submit(() -> world(worldId).syncGroup(requested));
    }

    public CompletionStage<GitConversion> convertSnapshots(WorldId worldId, ProgressListener progressListener) {
        return submit(() -> world(worldId).convert(progressListener));
    }

    public CompletionStage<Integer> oldFormatSnapshotCount(WorldId worldId) {
        return submit(() -> world(worldId).oldFormatCount());
    }

    public Path repositoryFor(WorldId worldId) {
        return settings.repository().resolve(worldId + REPOSITORY_SUFFIX).normalize();
    }

    public Path repositoryRoot() {
        return settings.repository();
    }

    public boolean rootListable() {
        return settings.folderOrigin().listable(settings.repository());
    }

    public boolean remoteConfigured(WorldId worldId) {
        return worldRemoteUrls.containsKey(worldId);
    }

    public CompletionStage<GitPreparedImport> prepareImport(String remoteUrl) {
        return submit(() -> new GitImporter(settings, runner).prepare(remoteUrl));
    }

    /** The found backups that a repository on this computer already holds under another commit. */
    public CompletionStage<Set<BackupId>> differingImports(List<GitImportCandidate> candidates) {
        return submit(() -> {
            Map<BackupId, String> local = new HashMap<>();
            for (WorldId world : candidates.stream().map(found -> found.manifest().worldId()).collect(Collectors.toSet())) {
                world(world).snapshots().forEach(snapshot -> local.put(snapshot.backupId(), snapshot.commitId()));
            }
            return candidates.stream()
                    .filter(found -> !found.commitId().equals(
                            local.getOrDefault(found.manifest().backupId(), found.commitId())))
                    .map(found -> found.manifest().backupId())
                    .collect(Collectors.toSet());
        });
    }

    public CompletionStage<Map<BackupId, GitImportInstallStatus>> installImport(GitPreparedImport prepared,
            List<GitImportCandidate> candidates) {
        Map<WorldId, List<GitImportCandidate>> byWorld = candidates.stream()
                .collect(Collectors.groupingBy(candidate -> candidate.manifest().worldId()));
        return submit(() -> {
            Map<BackupId, GitImportInstallStatus> statuses = new HashMap<>();
            GitImporter importer = new GitImporter(settings, runner);
            for (Map.Entry<WorldId, List<GitImportCandidate>> world : byWorld.entrySet()) {
                statuses.putAll(importer.install(
                        world(world.getKey()), prepared.repository(), world.getValue(), prepared.remote()));
            }
            return Map.copyOf(statuses);
        });
    }

    private GitToolHealth checkTools() throws InterruptedException {
        GitToolHealth health = new GitToolProbe(settings, runner).probe();
        if (health.available()) {
            workingTools.set(health);
        }
        return health;
    }

    private GitWorldRepository world(WorldId worldId) {
        return worlds.computeIfAbsent(worldId, world -> new GitWorldRepository(world,
                settings.withRepository(repositoryFor(world), Optional.ofNullable(worldRemoteUrls.get(world))),
                runner));
    }

    private Set<WorldId> discoverWorlds() throws IOException {
        Set<WorldId> discovered = new HashSet<>(worlds.keySet());
        if (!Files.isDirectory(settings.repository(), LinkOption.NOFOLLOW_LINKS)) {
            return discovered;
        }
        try (Stream<Path> folders = Files.list(settings.repository())) {
            for (Path folder : folders.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)).toList()) {
                String name = folder.getFileName().toString();
                if (name.endsWith(REPOSITORY_SUFFIX)) {
                    try {
                        discovered.add(WorldId.parse(name.substring(0, name.length() - REPOSITORY_SUFFIX.length())));
                    } catch (IllegalArgumentException _) {
                    }
                }
            }
        }
        return discovered;
    }

    private <T> CompletionStage<T> submit(AsyncTasks.InterruptibleOperation<T> operation) {
        return AsyncTasks.supplyInterruptible(executor, operation);
    }
}
