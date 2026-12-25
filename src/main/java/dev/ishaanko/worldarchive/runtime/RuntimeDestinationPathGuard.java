package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.model.ArtifactOwnership;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.WorldGitSnapshotStore;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import dev.ishaanko.worldarchive.support.ParallelWork;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Accepts another backup folder only when it already holds the listed backups, as after lost settings or a new drive
 * letter. It looks at names, sizes and Git refs and opens no archive; Verify and Restore read a backup in full.
 */
final class RuntimeDestinationPathGuard {
    private static final int WORLD_NAME_LENGTH = 24;

    private RuntimeDestinationPathGuard() {
    }

    static void requireZipFolders(
            RuntimeStoragePaths current, RuntimeStoragePaths replacement, List<BackupRecord> records) {
        List<BackupRecord> listed = holding(records, DestinationType.ZIP).stream()
                .filter(record -> copy(record, DestinationType.ZIP).ownership() != ArtifactOwnership.EXTERNAL)
                .filter(record -> !current.zipDirectory(record.manifest().worldId())
                        .equals(replacement.zipDirectory(record.manifest().worldId())))
                .toList();
        // Asked once per folder, because each look at a network drive that is away can take seconds.
        Map<Path, Boolean> folders = new HashMap<>();
        Predicate<Path> reachable = folder -> folders.computeIfAbsent(folder, Files::isDirectory);
        List<BackupRecord> missing = listed.stream().filter(record -> {
            long size = archiveSize(replacement, record, reachable);
            long original = size > 0 ? archiveSize(current, record, reachable) : 0;
            return size <= 0 || original >= 0 && original != size;
        }).toList();
        if (!missing.isEmpty()) {
            throw refusal("ZIP", listed.size(), missing, "",
                    "Copy the missing ones there first, or choose the folder that holds them all.");
        }
    }

    /** Negative when no archive is there, or its folder cannot be reached. */
    private static long archiveSize(RuntimeStoragePaths paths, BackupRecord record, Predicate<Path> reachable) {
        Path root = paths.zipDirectory(record.manifest().worldId());
        Path archive = root.resolve(copy(record, DestinationType.ZIP).artifactId().orElseThrow());
        if (!reachable.test(root) || !reachable.test(archive.getParent())) {
            return -1;
        }
        try {
            BasicFileAttributes attributes =
                    Files.readAttributes(archive, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attributes.isRegularFile() ? attributes.size() : -1;
        } catch (IOException missing) {
            return -1;
        }
    }

    static void requireGitFolder(
            WorldGitSnapshotStore current, WorldGitSnapshotStore replacement, List<BackupRecord> records) {
        List<BackupRecord> listed = holding(records, DestinationType.GIT);
        List<BackupRecord> absent = without(listed, replacement);
        // Cleanup keeps a backup listed whose only copy is on the remote, so no folder can hold it.
        List<BackupRecord> uploaded = absent.stream().filter(RuntimeDestinationPathGuard::uploaded).toList();
        List<BackupRecord> onlyUploaded = without(uploaded, current);
        List<BackupRecord> missing = absent.stream()
                .filter(record -> !onlyUploaded.contains(record)
                        || !replacement.remoteConfigured(record.manifest().worldId()))
                .toList();
        if (missing.isEmpty()) {
            return;
        }
        String advice;
        if (onlyUploaded.containsAll(missing)) {
            advice = "They were uploaded to a Git remote: add the remote of their world too, or choose the folder that"
                    + " holds them.";
        } else if (missing.stream().allMatch(record ->
                Files.notExists(replacement.repositoryFor(record.manifest().worldId()), LinkOption.NOFOLLOW_LINKS))) {
            advice = "Copy the missing .git folders there first, or choose the folder that holds them all.";
        } else {
            // A repository copied over another one would destroy the backups in it.
            advice = "Choose the folder that holds them all, or keep the folder used now.";
        }
        throw refusal("Git", listed.size(), missing, ".git", advice);
    }

    private static boolean uploaded(BackupRecord record) {
        DestinationResult copy = copy(record, DestinationType.GIT);
        return copy.ownership() == ArtifactOwnership.MANAGED && copy.syncStatus() == SyncStatus.SYNCED;
    }

    private static List<BackupRecord> without(List<BackupRecord> records, WorldGitSnapshotStore store) {
        Set<WorldId> worlds = records.stream().map(record -> record.manifest().worldId()).collect(Collectors.toSet());
        Set<BackupId> held = ConcurrentHashMap.newKeySet();
        try {
            ParallelWork.<WorldId, Exception>forEach(worlds, ParallelWork.CPU_WORKERS, world ->
                    AsyncTasks.await(store.listSnapshots(Optional.of(world)))
                            .forEach(snapshot -> held.add(snapshot.backupId())));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("The Git folder cannot change now, because Git could not read the backups in "
                    + store.repositoryRoot() + ": " + SafeText.from(failure, "no reason was given", 300), failure);
        }
        return records.stream().filter(record -> !held.contains(record.manifest().backupId())).toList();
    }

    private static List<BackupRecord> holding(List<BackupRecord> records, DestinationType type) {
        return records.stream()
                .filter(record -> record.result().destination(type).filter(DestinationResult::isDurable).isPresent())
                .toList();
    }

    private static DestinationResult copy(BackupRecord record, DestinationType type) {
        return record.result().destination(type).orElseThrow();
    }

    /** The settings screen shows 256 characters, so what to do comes before the backup. */
    private static IllegalArgumentException refusal(
            String type, int listed, List<BackupRecord> missing, String folderSuffix, String advice) {
        int held = listed - missing.size();
        BackupManifest first = missing.getFirst().manifest();
        return new IllegalArgumentException("The new " + type + " folder holds " + (held == 0 ? "none" : "only " + held)
                + " of the " + listed + " " + type + " backups in your list. " + advice + " Missing: "
                + SafeText.clean(first.worldName(), WORLD_NAME_LENGTH) + ", "
                + DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(first.createdAt())
                + ", in " + first.worldId() + folderSuffix
                + (missing.size() > 1 ? ", and " + (missing.size() - 1) + " more" : ""));
    }
}
