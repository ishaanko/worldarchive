package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import java.time.DayOfWeek;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

final class RetentionPlanner {
    private static final Comparator<BackupRecord> REPRESENTATIVE_ORDER = Comparator
            .comparing((BackupRecord record) -> record.manifest().trigger() == BackupTrigger.MANUAL)
            .thenComparingLong(record -> record.manifest().changedFileCount())
            .thenComparing(record -> record.manifest().createdAt())
            .thenComparing(record -> record.manifest().backupId());

    private RetentionPlanner() {
    }

    static Set<BackupId> protectedBackups(
            List<BackupRecord> records,
            StoragePolicy policy,
            ZoneId zoneId,
            BackupId verifiedSafetyFloor) {
        Set<BackupId> protectedIds = new HashSet<>();
        records.stream()
                .filter(record -> record.manifest().label().isPresent())
                .forEach(record -> protectedIds.add(record.manifest().backupId()));
        protectedIds.add(verifiedSafetyFloor);

        List<BackupRecord> remaining = records.stream()
                .sorted(Comparator.comparing((BackupRecord record) -> record.manifest().createdAt())
                        .thenComparing(record -> record.manifest().backupId())
                        .reversed())
                .toList();
        remaining = protectPeriods(remaining, policy.dailyCopies(),
                record -> record.manifest().createdAt().atZone(zoneId).toLocalDate(), protectedIds);
        remaining = protectPeriods(remaining, policy.weeklyCopies(),
                record -> record.manifest().createdAt().atZone(zoneId).toLocalDate()
                        .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)),
                protectedIds);
        protectPeriods(remaining, policy.monthlyCopies(),
                record -> YearMonth.from(record.manifest().createdAt().atZone(zoneId)), protectedIds);
        return Set.copyOf(protectedIds);
    }

    static List<BackupRecord> cleanupOrder(List<BackupRecord> records, Set<BackupId> protectedBackups) {
        return records.stream()
                .filter(record -> !protectedBackups.contains(record.manifest().backupId()))
                .sorted(REPRESENTATIVE_ORDER)
                .toList();
    }

    private static <K> List<BackupRecord> protectPeriods(
            List<BackupRecord> newestFirst,
            int periods,
            Function<BackupRecord, K> period,
            Set<BackupId> protectedIds) {
        Map<K, List<BackupRecord>> grouped = newestFirst.stream()
                .collect(Collectors.groupingBy(period, LinkedHashMap::new, Collectors.toList()));
        Set<K> taken = grouped.keySet().stream().limit(periods).collect(Collectors.toSet());
        taken.forEach(key -> protectedIds.add(
                grouped.get(key).stream().max(REPRESENTATIVE_ORDER).orElseThrow().manifest().backupId()));
        return newestFirst.stream().filter(record -> !taken.contains(period.apply(record))).toList();
    }
}
