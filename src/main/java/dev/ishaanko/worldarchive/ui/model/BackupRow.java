package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.GameVersionStamp;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

public record BackupRow(
        BackupId backupId,
        Instant createdAt,
        Optional<String> label,
        BackupTrigger trigger,
        List<DestinationResult> copies,
        long logicalSizeBytes,
        long changedFileCount,
        Optional<GameVersionStamp> gameVersion) {
    private static final int MAXIMUM_PROBLEM_LENGTH = 120;

    public BackupRow {
        copies = copies.stream().sorted(Comparator.comparing(DestinationResult::destination)).toList();
    }

    public static BackupRow from(BackupRecord record) {
        BackupManifest manifest = record.manifest();
        return new BackupRow(manifest.backupId(), manifest.createdAt(), manifest.label(), manifest.trigger(),
                record.result().destinations(), manifest.sourceByteCount(), manifest.changedFileCount(),
                manifest.gameVersion());
    }

    public boolean stored(DestinationType destination) {
        return copies.stream().anyMatch(copy -> copy.destination() == destination && copy.isDurable());
    }

    public boolean hasDurableCopy() {
        return copies.stream().anyMatch(DestinationResult::isDurable);
    }

    public SyncStatus gitSync() {
        return copies.stream()
                .filter(copy -> copy.destination() == DestinationType.GIT)
                .map(DestinationResult::syncStatus)
                .findFirst()
                .orElse(SyncStatus.NOT_CONFIGURED);
    }

    /** Why the last upload failed, in one sentence: a tooltip has no room for more. */
    public Optional<String> uploadProblem() {
        return copies.stream()
                .filter(copy -> copy.destination() == DestinationType.GIT)
                .filter(copy -> copy.status() == DestinationStatus.PENDING_SYNC)
                .flatMap(copy -> copy.message().stream())
                .map(message -> SafeText.clean(message.split("\\. ", 2)[0], MAXIMUM_PROBLEM_LENGTH))
                .findFirst();
    }

    public boolean onRemote() {
        return stored(DestinationType.GIT) && gitSync() == SyncStatus.SYNCED;
    }
}
