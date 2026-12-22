package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.SyncStatus;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

/** The backups one Sync uploads, oldest first, so the remote's main ends at the newest of them. */
public record SyncBatch(List<BackupRow> rows) {
    private static final int MAXIMUM_MESSAGE_LENGTH = 512;
    private static final int MAXIMUM_REASON_LENGTH = 60;

    public static SyncBatch of(List<BackupRow> selected) {
        return new SyncBatch(selected.stream()
                .sorted(Comparator.comparing(BackupRow::createdAt).thenComparing(BackupRow::backupId))
                .toList());
    }

    public List<BackupId> backupIds() {
        return rows.stream().map(BackupRow::backupId).toList();
    }

    /** One backup's progress event, measured over the whole batch; empty for a backup outside it. */
    public Optional<OperationProgress> inBatch(OperationProgress update, IntFunction<String> message) {
        int index = update.backupId().map(backupIds()::indexOf).orElse(-1);
        if (index < 0) {
            return Optional.empty();
        }
        long unit = Math.max(update.totalUnits(), 1);
        long done = update.totalUnits() == 0 ? 0 : update.completedUnits();
        return Optional.of(new OperationProgress(
                update.operationId(),
                update.worldId(),
                update.backupId(),
                update.operation(),
                update.phase(),
                index * unit + done,
                rows.size() * unit,
                SafeText.clean(message.apply(index + 1), MAXIMUM_MESSAGE_LENGTH)));
    }

    public Summary summarize(List<BackupResult> results) {
        Map<BackupId, BackupRow> byId = rows.stream()
                .collect(Collectors.toMap(BackupRow::backupId, Function.identity()));
        int uploaded = 0;
        List<Failure> failures = new ArrayList<>();
        for (BackupResult result : results) {
            Optional<DestinationResult> git = result.destinations().stream()
                    .filter(destination -> destination.destination() == DestinationType.GIT)
                    .findFirst();
            if (git.filter(SyncBatch::onRemote).isPresent()) {
                uploaded++;
                continue;
            }
            BackupRow row = byId.get(result.backupId());
            failures.add(new Failure(
                    row == null ? result.backupId().toString() : BackupText.name(row),
                    git.flatMap(DestinationResult::message)
                            .map(reason -> ending(SafeText.clean(reason, MAXIMUM_MESSAGE_LENGTH)))
                            .filter(reason -> !reason.isEmpty())));
        }
        return new Summary(uploaded, results.size(), failures);
    }

    // An upload error opens with the same words every time and names its cause last.
    private static String ending(String reason) {
        if (reason.length() <= MAXIMUM_REASON_LENGTH) {
            return reason;
        }
        int start = reason.length() - MAXIMUM_REASON_LENGTH;
        if (Character.isLowSurrogate(reason.charAt(start))) {
            start++;
        }
        return "..." + reason.substring(start).stripLeading();
    }

    private static boolean onRemote(DestinationResult git) {
        return git.status() == DestinationStatus.SUCCESS && git.syncStatus() == SyncStatus.SYNCED;
    }

    public record Summary(int uploaded, int total, List<Failure> failures) {
        // Three names with the end of each reason fit the screen's seven rows.
        public static final int MAXIMUM_SHOWN = 3;

        public BackupStatus status() {
            if (failures.isEmpty()) {
                return BackupStatus.SUCCESS;
            }
            return uploaded == 0 ? BackupStatus.FAILED : BackupStatus.PARTIAL_SUCCESS;
        }

        public List<Failure> shown() {
            return failures.subList(0, Math.min(failures.size(), MAXIMUM_SHOWN));
        }

        public int more() {
            return failures.size() - shown().size();
        }
    }

    public record Failure(String name, Optional<String> reason) {
    }
}
