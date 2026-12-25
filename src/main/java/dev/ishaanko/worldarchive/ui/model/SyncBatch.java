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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

/** The backups one Sync uploads, oldest first, so the remote's main ends at the newest of them. */
public record SyncBatch(List<BackupRow> rows) {
    private static final int MAXIMUM_MESSAGE_LENGTH = 512;
    /** Room for the cause and the next step, which come first. */
    private static final int MAXIMUM_REASON_LENGTH = 320;

    public static SyncBatch of(List<BackupRow> selected) {
        return new SyncBatch(selected.stream()
                .sorted(Comparator.comparing(BackupRow::createdAt).thenComparing(BackupRow::backupId))
                .toList());
    }

    public List<BackupId> backupIds() {
        return rows.stream().map(BackupRow::backupId).toList();
    }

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
        int notSent = 0;
        List<Failure> failures = new ArrayList<>();
        for (BackupResult result : results) {
            Optional<DestinationResult> git = result.destination(DestinationType.GIT);
            if (git.filter(SyncBatch::onRemote).isPresent()) {
                uploaded++;
                continue;
            }
            if (git.filter(copy -> copy.status() == DestinationStatus.SKIPPED).isPresent()) {
                notSent++;
                continue;
            }
            BackupRow row = byId.get(result.backupId());
            failures.add(new Failure(
                    row == null ? result.backupId().toString() : BackupText.name(row),
                    git.flatMap(DestinationResult::message)
                            .map(reason -> SafeText.clean(reason, MAXIMUM_REASON_LENGTH))
                            .filter(reason -> !reason.isEmpty())));
        }
        return new Summary(uploaded, notSent, results.size(), failures);
    }

    private static boolean onRemote(DestinationResult git) {
        return git.status() == DestinationStatus.SUCCESS && git.syncStatus() == SyncStatus.SYNCED;
    }

    /** Uploaded also counts backups the remote already held; not sent counts the ones Sync has nothing to send for. */
    public record Summary(int uploaded, int notSent, int total, List<Failure> failures) {
        public static final int MAXIMUM_SHOWN = 3;

        public BackupStatus status() {
            if (uploaded == total) {
                return BackupStatus.SUCCESS;
            }
            if (uploaded > 0) {
                return BackupStatus.PARTIAL_SUCCESS;
            }
            return failures.isEmpty() ? BackupStatus.SKIPPED : BackupStatus.FAILED;
        }

        /** The first failures; those with the same reason are one, under all of their names. */
        public List<Failure> shown() {
            Map<Optional<String>, String> names = new LinkedHashMap<>();
            failures.stream().limit(MAXIMUM_SHOWN).forEach(failure ->
                    names.merge(failure.reason(), failure.name(), (first, next) -> first + ", " + next));
            return names.entrySet().stream().map(shared -> new Failure(shared.getValue(), shared.getKey())).toList();
        }

        public int more() {
            return Math.max(0, failures.size() - MAXIMUM_SHOWN);
        }
    }

    public record Failure(String name, Optional<String> reason) {
    }
}
