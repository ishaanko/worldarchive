package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

final class RuntimeDestinationPathGuard {
    private RuntimeDestinationPathGuard() {
    }

    static void requireAllowed(
            RuntimeStoragePaths current,
            RuntimeStoragePaths replacement,
            List<BackupRecord> records) {
        boolean gitMoves = !current.gitRepository().equals(replacement.gitRepository());
        List<Path> archives = new ArrayList<>();
        for (BackupRecord record : records) {
            WorldId worldId = record.manifest().worldId();
            if (gitMoves && durableCopy(record, DestinationType.GIT).isPresent()) {
                throw new IllegalArgumentException("The Git folder cannot change while it holds backups that"
                        + " WorldArchive lists. Keep the folder, or delete those backups first.");
            }
            Path newFolder = replacement.zipDirectory(worldId);
            if (!current.zipDirectory(worldId).equals(newFolder)) {
                durableCopy(record, DestinationType.ZIP)
                        .ifPresent(copy -> archives.add(newFolder.resolve(copy.artifactId().orElseThrow())));
            }
        }
        requireInPlace(archives);
    }

    /** After lost settings or a new drive letter, the new folder is the one that already holds the backups. */
    private static void requireInPlace(List<Path> archives) {
        List<Path> missing = archives.stream()
                .filter(archive -> !Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS))
                .toList();
        if (missing.isEmpty()) {
            return;
        }
        if (missing.size() == archives.size()) {
            throw new IllegalArgumentException("A ZIP folder cannot change while it holds backups that"
                    + " WorldArchive lists. Keep the folder, or delete those backups first.");
        }
        throw new IllegalArgumentException("The new ZIP folder holds only " + (archives.size() - missing.size())
                + " of the " + archives.size() + " ZIP backups that WorldArchive lists. Keep the folder, or copy all"
                + " of them to the new one first. Files are missing in its subfolder "
                + missing.getFirst().getParent().getFileName());
    }

    private static Optional<DestinationResult> durableCopy(BackupRecord record, DestinationType type) {
        return record.result().destination(type).filter(DestinationResult::isDurable);
    }
}
