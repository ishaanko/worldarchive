package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.storage.git.GitConversion;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

public record GitConversionSummary(
        BackupStatus status,
        int converted,
        int unchanged,
        Optional<String> freed,
        List<Failure> shown,
        int more) {
    public static final int MAXIMUM_SHOWN = 3;
    private static final int MAXIMUM_REASON_LENGTH = 120;

    public record Failure(String name, String reason) {
    }

    public static GitConversionSummary of(GitConversion conversion) {
        int failed = conversion.failures().size();
        int converted = conversion.converted().size();
        BackupStatus status = failed == 0
                ? BackupStatus.SUCCESS
                : converted == 0 ? BackupStatus.FAILED : BackupStatus.PARTIAL_SUCCESS;
        List<Failure> shown = conversion.failures().stream()
                .sorted(Comparator.comparing(GitConversion.Failure::createdAt))
                .limit(MAXIMUM_SHOWN)
                .map(failure -> new Failure(BackupText.dateTime(failure.createdAt()),
                        SafeText.clean(failure.reason(), MAXIMUM_REASON_LENGTH)))
                .toList();
        Optional<String> freed = conversion.bytesFreed().isPresent()
                ? Optional.of(BackupText.bytes(conversion.bytesFreed().getAsLong()))
                : Optional.empty();
        return new GitConversionSummary(status, converted, conversion.unchanged(),
                freed, shown, failed - shown.size());
    }
}
