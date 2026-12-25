package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

// A backup counts as deleted only when no copy of it is left, because until then it stays listed.
public record DeleteBatchSummary(int deleted, int total, List<Detail> details) {
    private static final int MAXIMUM_SHOWN = 6;
    private static final int MAXIMUM_REASON_LENGTH = 160;

    public static DeleteBatchSummary from(List<BackupResult> results, List<BackupRow> rows) {
        Map<BackupId, BackupRow> confirmed = rows.stream()
                .collect(Collectors.toMap(BackupRow::backupId, Function.identity(), (first, second) -> first));
        int deleted = 0;
        List<Detail> details = new ArrayList<>();
        for (BackupResult result : results) {
            String name = confirmed.containsKey(result.backupId())
                    ? BackupText.name(confirmed.get(result.backupId()))
                    : result.backupId().toString();
            Optional<DestinationType> removed = result.destinations().stream()
                    .filter(destination -> !leftBehind(destination))
                    .map(DestinationResult::destination)
                    .findFirst();
            for (DestinationResult destination : result.destinations()) {
                destination.message().ifPresent(message -> details.add(new Detail(
                        name,
                        destination.destination(),
                        removed.filter(_ -> leftBehind(destination)),
                        SafeText.clean(message, MAXIMUM_REASON_LENGTH))));
            }
            if (result.destinations().stream().noneMatch(DeleteBatchSummary::leftBehind)) {
                deleted++;
            }
        }
        return new DeleteBatchSummary(deleted, results.size(), details);
    }

    public BackupStatus status() {
        if (deleted == total) {
            return BackupStatus.SUCCESS;
        }
        return deleted > 0 || partlyDeleted() ? BackupStatus.PARTIAL_SUCCESS : BackupStatus.FAILED;
    }

    /** Whether a backup lost one copy and kept the other. */
    public boolean partlyDeleted() {
        return details.stream().anyMatch(detail -> detail.removed().isPresent());
    }

    public List<Detail> shown() {
        return details.subList(0, Math.min(details.size(), MAXIMUM_SHOWN));
    }

    public int more() {
        return details.size() - shown().size();
    }

    private static boolean leftBehind(DestinationResult destination) {
        return destination.status() == DestinationStatus.FAILED
                || destination.status() == DestinationStatus.PENDING_SYNC;
    }

    /** What one copy reported; {@code removed} names the deleted copy of a backup whose {@code copy} is left. */
    public record Detail(String name, DestinationType copy, Optional<DestinationType> removed, String reason) {
    }
}
