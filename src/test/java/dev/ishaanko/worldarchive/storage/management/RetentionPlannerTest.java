package dev.ishaanko.worldarchive.storage.management;

import static dev.ishaanko.worldarchive.model.BackupTrigger.MANUAL;
import static dev.ishaanko.worldarchive.model.BackupTrigger.SCHEDULED;
import static dev.ishaanko.worldarchive.model.BackupTrigger.WORLD_EXIT;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

final class RetentionPlannerTest {
    private static final WorldId WORLD_ID = WorldId.create();

    @Test
    void protectsLabelsSafetyFloorAndTheBestDailyRepresentative() {
        BackupRecord automatic = record("automatic", "2026-07-31T18:00:00Z", WORLD_EXIT, 100);
        BackupRecord manualLight = record("manual-light", "2026-07-31T12:00:00Z", MANUAL, 1);
        BackupRecord manualHeavy = record("manual-heavy", "2026-07-31T08:00:00Z", MANUAL, 5);
        BackupRecord labeled = record("labeled", "2026-06-01T12:00:00Z", SCHEDULED, 0, Optional.of("Milestone"));
        BackupRecord safety = record("safety", "2026-05-01T12:00:00Z");

        Set<BackupId> protectedIds = RetentionPlanner.protectedBackups(
                List.of(automatic, manualLight, manualHeavy, labeled, safety),
                new StoragePolicy(1_000, 1, 0, 0), ZoneOffset.UTC, safety.manifest().backupId());

        assertEquals(ids(manualHeavy, labeled, safety), protectedIds);
    }

    @Test
    void usesSeparateRecentDailyWeeklyAndMonthlyWindows() {
        BackupRecord dayZero = record("day-zero", "2026-07-31T12:00:00Z");
        BackupRecord dayOne = record("day-one", "2026-07-30T12:00:00Z");
        BackupRecord weekOne = record("week-one", "2026-07-20T12:00:00Z");
        BackupRecord weekTwo = record("week-two", "2026-07-13T12:00:00Z");
        BackupRecord monthOne = record("month-one", "2026-06-01T12:00:00Z");
        BackupRecord removable = record("removable", "2026-05-01T12:00:00Z");

        Set<BackupId> protectedIds = RetentionPlanner.protectedBackups(
                List.of(dayZero, dayOne, weekOne, weekTwo, monthOne, removable),
                new StoragePolicy(1_000, 2, 2, 1),
                ZoneOffset.UTC,
                dayZero.manifest().backupId());

        assertEquals(ids(dayZero, dayOne, weekOne, weekTwo, monthOne), protectedIds);
    }

    @Test
    void keepsTheSevenMostRecentLocalDaysAcrossADaylightSavingChange() {
        ZoneId newYork = ZoneId.of("America/New_York");
        List<BackupRecord> records = new ArrayList<>();
        Set<BackupId> expected = new HashSet<>();
        LocalDate lastDay = LocalDate.of(2026, 11, 4);
        for (LocalDate day = LocalDate.of(2026, 10, 25); !day.isAfter(lastDay); day = day.plusDays(1)) {
            BackupRecord morning = record("morning " + day, day.atTime(8, 0).atZone(newYork).toInstant().toString(),
                    SCHEDULED, 5);
            BackupRecord evening = record("evening " + day, day.atTime(22, 30).atZone(newYork).toInstant().toString(),
                    SCHEDULED, 1);
            records.add(morning);
            records.add(evening);
            if (day.isAfter(lastDay.minusDays(7))) {
                expected.add(morning.manifest().backupId());
            }
        }
        BackupId newestMorning = records.get(records.size() - 2).manifest().backupId();

        Set<BackupId> protectedIds = RetentionPlanner.protectedBackups(
                records, new StoragePolicy(1_000, 7, 0, 0), newYork, newestMorning);

        assertEquals(expected, protectedIds);
    }

    @Test
    void cleanupStartsWithAutomaticLightAndOldBackups() {
        BackupRecord oldAutomatic = record("old-automatic", "2026-05-01T12:00:00Z", SCHEDULED, 1);
        BackupRecord newAutomatic = record("new-automatic", "2026-06-01T12:00:00Z", WORLD_EXIT, 1);
        BackupRecord changedAutomatic = record("changed-automatic", "2026-04-01T12:00:00Z", SCHEDULED, 2);
        BackupRecord manual = record("manual", "2026-03-01T12:00:00Z", MANUAL, 0);

        List<BackupRecord> cleanup = RetentionPlanner.cleanupOrder(
                List.of(manual, changedAutomatic, newAutomatic, oldAutomatic), Set.of());

        assertEquals(List.of(oldAutomatic, newAutomatic, changedAutomatic, manual), cleanup);
    }

    private static Set<BackupId> ids(BackupRecord... records) {
        return Stream.of(records).map(record -> record.manifest().backupId()).collect(Collectors.toSet());
    }

    private static BackupRecord record(String identity, String createdAt) {
        return record(identity, createdAt, SCHEDULED, 0);
    }

    private static BackupRecord record(String identity, String createdAt, BackupTrigger trigger, long changedFiles) {
        return record(identity, createdAt, trigger, changedFiles, Optional.empty());
    }

    private static BackupRecord record(
            String identity, String createdAt, BackupTrigger trigger, long changedFiles, Optional<String> label) {
        BackupId backupId = new BackupId(UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)));
        Instant created = Instant.parse(createdAt);
        BackupManifest manifest = BackupManifest.create(backupId, WORLD_ID, "Storage Test World", label, created,
                trigger, 1, 100, changedFiles, "a".repeat(64), "b".repeat(64), Optional.empty());
        return new BackupRecord(manifest, new BackupResult(backupId, WORLD_ID, List.of(), created.plusSeconds(1)));
    }
}
