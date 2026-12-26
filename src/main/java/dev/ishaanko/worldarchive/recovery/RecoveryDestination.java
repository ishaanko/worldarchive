package dev.ishaanko.worldarchive.recovery;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

interface RecoveryDestination {
    DestinationType type();

    Outcome verify(BackupRecord record, DestinationResult copy) throws Exception;

    void restore(BackupRecord record, DestinationResult copy, Path emptyStaging) throws Exception;

    // An interrupt does not stop a delete; every backup gets a result that says what happened. Skipped means that no
    // copy was found: it leaves the list, but it may still be in a folder that the settings do not name.
    Deletions delete(WorldId worldId, List<BackupRecord> records);

    /** A backup that was deleted only on the remote may still be in another folder too. */
    record Deletions(Map<BackupId, DestinationResult> results, Set<BackupId> onlyOnRemote) {
    }

    record Outcome(VerificationStatus status, Optional<String> message) {
        static Outcome verified() {
            return new Outcome(VerificationStatus.VERIFIED, Optional.empty());
        }

        static Outcome failed(String reason) {
            return new Outcome(VerificationStatus.FAILED, Optional.of(reason));
        }
    }
}
