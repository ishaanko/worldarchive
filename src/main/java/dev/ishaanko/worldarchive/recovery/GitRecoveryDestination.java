package dev.ishaanko.worldarchive.recovery;

import dev.ishaanko.worldarchive.importing.FileImportSourceRegistry;
import dev.ishaanko.worldarchive.importing.ImportSource;
import dev.ishaanko.worldarchive.model.ArtifactOwnership;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ImportSourceId;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitConversion;
import dev.ishaanko.worldarchive.storage.git.GitDeletion;
import dev.ishaanko.worldarchive.storage.git.GitGroupSync;
import dev.ishaanko.worldarchive.storage.git.GitSnapshot;
import dev.ishaanko.worldarchive.storage.git.GitVerification;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

final class GitRecoveryDestination implements RecoveryDestination {
    private static final String NO_REMOTE = "This computer no longer has this backup. This world has no Git remote in"
            + " its settings now: if the backup was uploaded before, that copy was not deleted there.";

    // Must also be true when the remote could not be listed first. The delete summary shows 160 characters.
    private static final String FORMER_REMOTE = "This computer and the world's Git remote no longer have this backup."
            + " If it was uploaded to another address before, that copy is still there.";

    private static final String KEPT_ON_REMOTE = "Only a copy on a Git remote is left, and this world has no"
            + " remote in its settings, so the backup was kept. Add the remote again in the world's settings,"
            + " then delete the backup again.";

    // The delete screen shows 160 characters.
    private static final String NOT_FOUND = "No copy was in the Git folder, so nothing was deleted. If it is in another"
            + " folder, choose that one in the settings to list it again.";

    private static final String NOT_FOUND_UPLOADED = "Nothing was deleted: no copy is in the Git folder or on the world's remote."
            + " If one is in another folder or at an earlier address, that copy is still there.";

    private static final String ONLY_ON_REMOTE = "Deleted from the Git remote. No copy was in the Git folder. If one is in"
            + " another folder, it is still there.";

    private static final String IMPORTED = "Imported backups are not uploaded to this world's remote.";

    private static final String NO_LOCAL_COPY = "WorldArchive found no copy on this computer to upload.";

    private final WorldGitSnapshotStore git;

    private final FileImportSourceRegistry sources;

    GitRecoveryDestination(WorldGitSnapshotStore git, FileImportSourceRegistry sources) {
        this.git = git;
        this.sources = sources;
    }

    @Override
    public DestinationType type() {
        return DestinationType.GIT;
    }

    @Override
    public Outcome verify(BackupRecord record, DestinationResult copy) throws Exception {
        WorldId worldId = record.manifest().worldId();
        BackupId backupId = record.manifest().backupId();
        requireArtifact(record, copy);
        GitVerification verification;
        if (copy.ownership() == ArtifactOwnership.EXTERNAL) {
            verification = hydrateExternal(record, copy);
        } else if (git.remoteConfigured(worldId)) {
            verification = RecoverySupport.awaitStopped(git.verifyRestorableSnapshot(worldId, backupId, record.manifest()));
        } else {
            verification = RecoverySupport.awaitStopped(git.verifyCurrentSnapshot(worldId, backupId));
        }
        if (!verification.valid()) {
            return Outcome.failed(verification.message());
        }
        return verification.manifest().filter(record.manifest()::equals).isPresent()
                ? Outcome.verified()
                : Outcome.failed("The Git snapshot holds a different backup than the backup list says");
    }

    @Override
    public void restore(BackupRecord record, DestinationResult copy, Path emptyStaging) throws Exception {
        requireArtifact(record, copy);
        if (copy.ownership() == ArtifactOwnership.EXTERNAL) {
            GitVerification hydrated = hydrateExternal(record, copy);
            if (!hydrated.valid()) {
                throw new BackupRecoveryException(hydrated.message());
            }
        }
        RecoverySupport.awaitStopped(git.restoreSnapshot(
                record.manifest().worldId(), record.manifest().backupId(), record.manifest(), emptyStaging));
    }

    // A copy on a remote that left the settings cannot be deleted from here: a backup with only that copy is kept.
    @Override
    public Deletions delete(WorldId worldId, List<BackupRecord> records) {
        Map<BackupId, DestinationResult> copies = new LinkedHashMap<>();
        records.forEach(record -> copies.put(record.manifest().backupId(),
                RecoverySupport.copy(record, DestinationType.GIT).orElseThrow()));
        Map<BackupId, DestinationResult> results = new LinkedHashMap<>();
        Set<BackupId> onlyOnRemote = new HashSet<>();
        Set<BackupId> stored = copies.entrySet().stream()
                .filter(entry -> entry.getValue().ownership() != ArtifactOwnership.EXTERNAL)
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
        if (!stored.isEmpty()) {
            results.putAll(deleteStored(worldId, stored, copies, onlyOnRemote));
        }
        copies.forEach((backupId, copy) -> {
            if (copy.ownership() == ArtifactOwnership.EXTERNAL) {
                results.put(backupId, deleteLocalOnly(worldId, backupId, copy));
            }
        });
        unlinkImported(copies, results);
        return new Deletions(results, onlyOnRemote);
    }

    private Map<BackupId, DestinationResult> deleteStored(
            WorldId worldId,
            Set<BackupId> backupIds,
            Map<BackupId, DestinationResult> copies,
            Set<BackupId> onlyOnRemote) {
        boolean remote = git.remoteConfigured(worldId);
        // A failed upload to a new address replaces the synced mark of the former one.
        Set<BackupId> maybeUploaded = backupIds.stream()
                .filter(backupId -> Set.of(SyncStatus.SYNCED, SyncStatus.PENDING, SyncStatus.FAILED)
                        .contains(copies.get(backupId).syncStatus()))
                .collect(Collectors.toSet());
        Set<BackupId> onRemote;
        Map<BackupId, GitDeletion> deletions;
        try {
            onRemote = remote && !maybeUploaded.isEmpty() ? listedOnRemote(worldId) : Set.of();
            deletions = RecoverySupport.awaitStopped(git.deleteSnapshots(worldId, backupIds));
        } catch (Exception failure) {
            String reason = SafeText.from(failure, "The Git delete failed", 1_024);
            return backupIds.stream().collect(Collectors.toMap(
                    backupId -> backupId, backupId -> DestinationResult.failed(DestinationType.GIT, reason)));
        }
        Map<BackupId, DestinationResult> results = new LinkedHashMap<>();
        for (BackupId backupId : backupIds) {
            DestinationResult copy = copies.get(backupId);
            GitDeletion deletion = deletions.getOrDefault(backupId, new GitDeletion(
                    GitDeletion.Outcome.FAILED, "Git did not report on this backup; delete it again"));
            Optional<String> note = Optional.of(remote ? FORMER_REMOTE : NO_REMOTE)
                    .filter(_ -> maybeUploaded.contains(backupId) && !onRemote.contains(backupId));
            results.put(backupId, switch (deletion.outcome()) {
                case DELETED -> deleted(copy, note);
                case DELETED_FROM_REMOTE -> {
                    onlyOnRemote.add(backupId);
                    yield deleted(copy, Optional.of(ONLY_ON_REMOTE));
                }
                case NOT_FOUND -> DestinationResult.skipped(
                        DestinationType.GIT, maybeUploaded.contains(backupId) ? NOT_FOUND_UPLOADED : NOT_FOUND);
                case REMOTE_NOT_CONFIGURED -> copy.syncStatus() == SyncStatus.SYNCED
                        ? DestinationResult.failed(DestinationType.GIT, KEPT_ON_REMOTE)
                        : DestinationResult.skipped(DestinationType.GIT, NOT_FOUND);
                case FAILED -> DestinationResult.failed(DestinationType.GIT, deletion.message());
            });
        }
        return results;
    }

    // Without a list the delete still goes on: it reports an unreachable remote itself, and creates a repository that
    // was removed by hand.
    private Set<BackupId> listedOnRemote(WorldId worldId) throws InterruptedException {
        try {
            return RecoverySupport.awaitStopped(git.remoteSnapshotCommits(worldId)).keySet();
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            return Set.of();
        }
    }

    private DestinationResult deleteLocalOnly(WorldId worldId, BackupId backupId, DestinationResult copy) {
        try {
            return RecoverySupport.awaitStopped(git.deleteLocalSnapshot(worldId, backupId))
                    ? deleted(copy, Optional.empty())
                    : DestinationResult.skipped(DestinationType.GIT, NOT_FOUND);
        } catch (Exception failure) {
            return DestinationResult.failed(DestinationType.GIT, SafeText.from(failure, "The Git delete failed", 1_024));
        }
    }

    private void unlinkImported(Map<BackupId, DestinationResult> copies, Map<BackupId, DestinationResult> results) {
        Map<BackupId, ImportSourceId> unlinked = new LinkedHashMap<>();
        copies.forEach((backupId, copy) -> copy.importSourceId()
                .filter(ignored -> results.get(backupId).status() == DestinationStatus.SUCCESS)
                .ifPresent(sourceId -> unlinked.put(backupId, sourceId)));
        try {
            sources.unlink(unlinked);
        } catch (Exception failure) {
            unlinked.keySet().forEach(backupId -> results.computeIfPresent(backupId, (ignored, result) ->
                    result.withState(DestinationStatus.SUCCESS, Optional.of("Deleted. The record of where it was"
                            + " imported from could not be updated: " + SafeText.from(failure, "", 512)),
                            result.syncStatus())));
        }
    }

    /** A copy that Sync cannot send comes back as skipped with the reason; its record must stay as it is. */
    DestinationResult sync(BackupRecord record, DestinationResult copy, RemoteSilence silence,
            Consumer<String> progress) throws Exception {
        requireArtifact(record, copy);
        WorldId worldId = record.manifest().worldId();
        BackupId backupId = record.manifest().backupId();
        if (copy.ownership() != ArtifactOwnership.MANAGED) {
            return notSent(copy, IMPORTED);
        }
        if (!storedHere(worldId, backupId)) {
            // Never uploaded and not found here, for example on an unplugged drive: that stays a failed sync.
            return copy.syncStatus() == SyncStatus.SYNCED ? notSent(copy, NO_LOCAL_COPY) : copy;
        }
        if (silence.message().isPresent()) {
            return DestinationResult.pendingSync(
                    DestinationType.GIT, copy.artifactId().orElseThrow(), silence.message().get());
        }
        DestinationResult uploaded = RecoverySupport.awaitStopped(
                git.syncSnapshot(worldId, backupId, silence.signIn(progress)));
        silence.observe(uploaded);
        return uploaded;
    }

    /** Uploads the backups that can go together; it leaves the others to {@link #sync}. */
    GitGroupSync syncGroup(WorldId worldId, List<BackupRecord> records, RemoteSilence silence) throws Exception {
        List<BackupId> sendable = records.stream()
                .filter(record -> RecoverySupport.copy(record, DestinationType.GIT)
                        .filter(copy -> copy.ownership() == ArtifactOwnership.MANAGED && namesArtifact(record, copy))
                        .isPresent())
                .map(record -> record.manifest().backupId())
                .toList();
        if (sendable.size() < 2 || !git.remoteConfigured(worldId) || silence.message().isPresent()) {
            return new GitGroupSync(Set.of(), Optional.empty());
        }
        GitGroupSync uploaded = RecoverySupport.awaitStopped(git.syncSnapshots(worldId, sendable));
        if (!uploaded.synced().isEmpty()) {
            silence.answered();
        }
        return uploaded;
    }

    private static DestinationResult notSent(DestinationResult copy, String reason) {
        return DestinationResult.skipped(DestinationType.GIT, reason).withSync(copy.syncStatus());
    }

    GitConversion convert(WorldId worldId, ProgressListener listener) throws Exception {
        return RecoverySupport.awaitStopped(git.convertSnapshots(worldId, listener));
    }

    private boolean storedHere(WorldId worldId, BackupId backupId) throws Exception {
        return RecoverySupport.awaitStopped(git.listSnapshots(Optional.of(worldId))).stream()
                .anyMatch(snapshot -> snapshot.backupId().equals(backupId));
    }

    private static DestinationResult deleted(DestinationResult copy, Optional<String> note) {
        return copy.withState(DestinationStatus.SUCCESS, note, copy.syncStatus());
    }

    private static boolean namesArtifact(BackupRecord record, DestinationResult copy) {
        String expected = GitSnapshot.refName(record.manifest().worldId(), record.manifest().backupId());
        return copy.artifactId().filter(expected::equals).isPresent();
    }

    private static void requireArtifact(BackupRecord record, DestinationResult copy) {
        if (!namesArtifact(record, copy)) {
            throw new BackupRecoveryException("The backup list names another Git snapshot for this backup");
        }
    }

    private GitVerification hydrateExternal(BackupRecord record, DestinationResult copy) throws Exception {
        ImportSource source = sources.find(copy.importSourceId().orElseThrow())
                .filter(found -> found.mode() == ImportSource.Mode.GIT_REMOTE_BACKED)
                .orElseThrow(() -> new BackupRecoveryException("The repository this backup is linked to is no"
                        + " longer recorded. Import the repository again."));
        ImportSource.Binding binding = source.artifact(record.manifest().backupId())
                .filter(found -> found.worldId().equals(record.manifest().worldId()))
                .orElseThrow(() -> new BackupRecoveryException("The linked repository no longer lists this"
                        + " backup. Import the repository again."));
        return RecoverySupport.awaitStopped(git.hydrateExternalSnapshot(
                record.manifest().worldId(),
                record.manifest().backupId(),
                record.manifest(),
                binding.fingerprint(),
                source.location()));
    }
}
