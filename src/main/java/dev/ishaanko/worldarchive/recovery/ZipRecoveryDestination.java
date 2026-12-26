package dev.ishaanko.worldarchive.recovery;

import dev.ishaanko.worldarchive.model.ArtifactOwnership;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStore;
import dev.ishaanko.worldarchive.storage.zip.ZipBackupStoreResolver;
import dev.ishaanko.worldarchive.storage.zip.ZipVerification;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

final class ZipRecoveryDestination implements RecoveryDestination {
    private static final String MISSING_ARCHIVE = "The ZIP archive is missing or is not a regular file.";

    private static final String OTHER_BACKUP = "The ZIP archive holds a different backup than the backup list says";

    // The delete screen shows 160 characters.
    private static final String NOT_FOUND = "No file was in the ZIP folder, so nothing was deleted. If it is in another"
            + " folder, choose that one in the settings to list it again.";

    private final ZipBackupStoreResolver stores;

    ZipRecoveryDestination(ZipBackupStoreResolver stores) {
        this.stores = stores;
    }

    @Override
    public DestinationType type() {
        return DestinationType.ZIP;
    }

    @Override
    public Outcome verify(BackupRecord record, DestinationResult copy) throws IOException {
        if (copy.ownership() == ArtifactOwnership.EXTERNAL) {
            return Outcome.failed(MISSING_ARCHIVE);
        }
        ZipVerification verification = store(record).verify(archivePath(record, copy));
        if (!verification.valid()) {
            return Outcome.failed(verification.problems().getFirst());
        }
        if (verification.manifest().filter(record.manifest()::equals).isEmpty()) {
            return Outcome.failed(OTHER_BACKUP);
        }
        return verification.warnings().isEmpty()
                ? Outcome.verified()
                : new Outcome(VerificationStatus.VERIFIED, Optional.of(String.join(" ", verification.warnings())));
    }

    @Override
    public void restore(BackupRecord record, DestinationResult copy, Path emptyStaging) throws Exception {
        if (copy.ownership() == ArtifactOwnership.EXTERNAL) {
            throw new BackupRecoveryException(MISSING_ARCHIVE);
        }
        if (!store(record).materialize(archivePath(record, copy), emptyStaging).equals(record.manifest())) {
            throw new BackupRecoveryException(OTHER_BACKUP);
        }
    }

    @Override
    public Deletions delete(WorldId worldId, List<BackupRecord> records) {
        Map<BackupId, DestinationResult> results = new LinkedHashMap<>();
        for (BackupRecord record : records) {
            DestinationResult copy = RecoverySupport.copy(record, DestinationType.ZIP).orElseThrow();
            try {
                boolean found = copy.ownership() == ArtifactOwnership.EXTERNAL || deleteArchive(record, copy);
                results.put(record.manifest().backupId(), found
                        ? copy.withState(DestinationStatus.SUCCESS, Optional.empty(), copy.syncStatus())
                        : DestinationResult.skipped(DestinationType.ZIP, NOT_FOUND));
            } catch (IOException | RuntimeException failure) {
                results.put(record.manifest().backupId(), DestinationResult.failed(
                        DestinationType.ZIP, SafeText.from(failure, "The ZIP archive could not be deleted", 1_024)));
            }
        }
        return new Deletions(results, Set.of());
    }

    private boolean deleteArchive(BackupRecord record, DestinationResult copy) throws IOException {
        ZipBackupStore store = store(record);
        Path listed = archivePath(record, copy);
        Path current = store.root()
                .resolve(record.manifest().worldId().toString())
                .resolve(ZipBackupStore.archiveFilename(record.manifest()));
        return store.delete(listed) || store.delete(current);
    }

    private Path archivePath(BackupRecord record, DestinationResult copy) {
        String prefix = record.manifest().worldId() + "/";
        String artifact = copy.artifactId().orElseThrow();
        String filename = artifact.startsWith(prefix) ? artifact.substring(prefix.length()) : "";
        String identity = record.manifest().backupId() + ".zip";
        boolean ownName = (filename.endsWith("_" + identity) || filename.endsWith(" - " + identity))
                && filename.indexOf('/') < 0
                && filename.indexOf('\\') < 0;
        Path folder = store(record).root().resolve(record.manifest().worldId().toString());
        Path archive = folder.resolve(filename).normalize();
        if (!ownName || !folder.equals(archive.getParent())) {
            throw new BackupRecoveryException("The backup list names another ZIP archive for this backup");
        }
        return archive;
    }

    private ZipBackupStore store(BackupRecord record) {
        return stores.store(record.manifest().worldId());
    }
}
