package dev.ishaanko.worldarchive.ui.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.GameVersionStamp;
import dev.ishaanko.worldarchive.model.OperationId;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.git.GitConversion;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class BackupFeedbackModelTest {
    private static final BackupId BACKUP_ID = BackupId.parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final WorldId WORLD_ID = WorldId.parse("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

    @Test
    void synchronizationReportsTheGitCopyOnly() {
        BackupOutcomeSummary synced = BackupOutcomeSummary.from(BackupOperation.SYNC, result(BACKUP_ID,
                DestinationResult.success(DestinationType.GIT, "git-object").withSync(SyncStatus.SYNCED),
                DestinationResult.success(DestinationType.ZIP, "zip-object")));
        assertEquals(BackupStatus.SUCCESS, synced.status());
        assertEquals("Backup synchronized", synced.headline());
        assertEquals(List.of("GIT: synced"), synced.lines());

        BackupOutcomeSummary failed = BackupOutcomeSummary.from(BackupOperation.SYNC, result(BACKUP_ID,
                DestinationResult.pendingSync(DestinationType.GIT, "git-object", "Remote rejected the update")
                        .withSync(SyncStatus.FAILED)));
        assertEquals(BackupStatus.FAILED, failed.status());
        assertEquals("Backup synchronization failed", failed.headline());
        assertEquals(List.of("GIT: sync failed · Remote rejected the update"), failed.lines());
    }

    @Test
    void verificationIsIncompleteWhileACopyCouldNotBeChecked() {
        BackupOutcomeSummary summary = BackupOutcomeSummary.from(BackupOperation.VERIFY, result(BACKUP_ID,
                DestinationResult.success(DestinationType.GIT, "git-object")
                        .withVerification(VerificationStatus.VERIFIED),
                DestinationResult.success(DestinationType.ZIP, "zip-object")
                        .withVerification(VerificationStatus.UNAVAILABLE)));

        assertEquals(BackupStatus.PARTIAL_SUCCESS, summary.status());
        assertEquals("Backup verification incomplete", summary.headline());
        assertEquals(List.of("GIT: verified", "ZIP: verification unavailable"), summary.lines());
    }

    @Test
    void aBatchDeleteCountsOnlyBackupsWithNoCopyLeftAndNamesTheRest() {
        BackupId removed = BackupId.parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1");
        BackupId refused = BackupId.parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa2");
        BackupId pending = BackupId.parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa3");
        List<BackupRow> rows = List.of(row(removed, "Kept base"), row(refused, "Before the raid"), row(pending, "Farm"));
        BackupResult success = result(removed, DestinationResult.success(DestinationType.ZIP, "zip"));
        BackupResult partlyDeleted = result(refused,
                DestinationResult.success(DestinationType.ZIP, "zip"),
                DestinationResult.failed(DestinationType.GIT, "remote refused"));
        BackupResult remoteWaits = result(pending,
                DestinationResult.success(DestinationType.ZIP, "zip"),
                DestinationResult.pendingSync(DestinationType.GIT, "refs/heads/x", "deletion pending on the remote"));

        BackupResult untouched = result(refused, DestinationResult.failed(DestinationType.ZIP, "file is locked"));

        DeleteBatchSummary all = DeleteBatchSummary.from(List.of(success), rows);
        assertEquals(BackupStatus.SUCCESS, all.status());
        assertEquals(1, all.deleted());
        assertTrue(all.details().isEmpty());

        DeleteBatchSummary partial = DeleteBatchSummary.from(List.of(success, partlyDeleted), rows);
        assertEquals(BackupStatus.PARTIAL_SUCCESS, partial.status());
        assertEquals(1, partial.deleted());
        assertEquals(2, partial.total());
        assertEquals(List.of(new DeleteBatchSummary.Detail(BackupText.name(rows.get(1)), DestinationType.GIT,
                Optional.of(DestinationType.ZIP), "remote refused")), partial.details());

        DeleteBatchSummary copiesOnly = DeleteBatchSummary.from(List.of(partlyDeleted, remoteWaits), rows);
        assertEquals(BackupStatus.PARTIAL_SUCCESS, copiesOnly.status());
        assertEquals(0, copiesOnly.deleted());
        assertTrue(copiesOnly.partlyDeleted());
        assertEquals(List.of(BackupText.name(rows.get(1)), BackupText.name(rows.get(2))),
                copiesOnly.details().stream().map(DeleteBatchSummary.Detail::name).toList());

        DeleteBatchSummary none = DeleteBatchSummary.from(List.of(untouched), rows);
        assertEquals(BackupStatus.FAILED, none.status());
        assertFalse(none.partlyDeleted());

        BackupResult zipNotFound = result(refused, DestinationResult.failed(DestinationType.GIT, "remote refused"),
                DestinationResult.skipped(DestinationType.ZIP, "no file"));
        assertFalse(DeleteBatchSummary.from(List.of(zipNotFound), rows).partlyDeleted(), "no copy was deleted");
        DeleteBatchSummary notFound = DeleteBatchSummary.from(
                List.of(result(refused, DestinationResult.skipped(DestinationType.ZIP, "no file"))), rows);
        assertEquals(BackupStatus.PARTIAL_SUCCESS, notFound.status());
        assertEquals(0, notFound.deleted());
        assertEquals(1, notFound.notFound());
    }

    @Test
    void aSyncBatchShowsItsProgress() {
        BackupRow row = row(BACKUP_ID, "Base");
        BackupRow other = row(BackupId.create(), "Farm");
        SyncBatch batch = SyncBatch.of(List.of(row, other));
        BackupId second = batch.backupIds().getLast();
        OperationProgress progress = new OperationProgress(OperationId.create(), WORLD_ID, Optional.of(second),
                BackupOperation.SYNC, OperationPhase.PREPARING, 1, 2, "Uploading");

        OperationProgress shown = batch.inBatch(progress, position -> position + " of 2").orElseThrow();
        assertEquals("2 of 2", shown.message());
        assertEquals(0.75, shown.fraction().orElseThrow());
    }

    @Test
    void aSyncBatchSaysTheCauseAndTheNextStepOnceForAllBackupsThatShareThem() {
        String signIn = "Git could not sign in to github.com on its own. On Linux, Git first needs a credential helper."
                + " Choose Sync and use Git's sign-in window. If none opens, run \"echo url=https://github.com/ | git"
                + " credential fill | git credential approve\" in a terminal (copy it from the README), then choose"
                + " Sync.";
        String damaged = "The upload failed, and this backup is damaged on this computer: one of its large files is"
                + " missing or no longer holds what was backed up. Make a new backup to keep the world as it is now.";
        List<String> reasons = List.of(
                signIn + " This computer's Git copy is safe. Git command failed: fatal: could not read Username for"
                        + " 'https://github.com': terminal prompts disabled",
                damaged + " Verify shows which other backups are damaged.");
        List<BackupId> ids = IntStream.range(0, 5).mapToObj(_ -> BackupId.create()).toList();
        SyncBatch batch = SyncBatch.of(
                IntStream.range(0, 5).mapToObj(index -> row(ids.get(index), "B" + index)).toList());

        SyncBatch.Summary summary = batch.summarize(IntStream.range(0, 5).mapToObj(index -> result(ids.get(index),
                DestinationResult.pendingSync(DestinationType.GIT, "git", reasons.get(index == 1 ? 1 : 0)))).toList());

        assertEquals(Optional.of("Git could not sign in to github.com on its own"),
                row(BACKUP_ID, "Base", DestinationResult.pendingSync(DestinationType.GIT, "git", reasons.getFirst()))
                        .uploadProblem());
        assertEquals(2, summary.shown().size(), summary.toString());
        SyncBatch.Failure shared = summary.shown().getFirst();
        assertTrue(shared.name().contains("B0") && shared.name().contains("B2"), shared.name());
        assertTrue(shared.reason().orElseThrow().startsWith(signIn), shared.toString());
        assertTrue(summary.shown().getLast().reason().orElseThrow().startsWith(damaged), summary.toString());
        assertEquals(2, summary.more());
    }

    @Test
    void theConversionSummarySaysWhatIsLeftInTheOldFormat() {
        Instant start = Instant.parse("2026-09-01T12:00:00Z");
        List<GitConversion.Failure> failures = IntStream.range(0, 5)
                .map(index -> 4 - index)
                .mapToObj(index -> new GitConversion.Failure(
                        BackupId.create(), start.plusSeconds(index), "damaged " + index))
                .toList();

        GitConversionSummary partial = GitConversionSummary.of(
                new GitConversion(List.of(BACKUP_ID), 1, failures, OptionalLong.of(3_000_000), false));

        assertEquals(BackupStatus.PARTIAL_SUCCESS, partial.status());
        assertEquals(2, partial.more());
        assertEquals(new GitConversionSummary.Failure(BackupText.dateTime(start), "damaged 0"),
                partial.shown().getFirst());
        assertEquals(BackupStatus.FAILED,
                GitConversionSummary.of(new GitConversion(List.of(), 0, failures, OptionalLong.empty(), false)).status());
    }

    @Test
    void theRestoreScreenWarnsWhenTheBackupIsFromAnotherGameVersion() {
        Optional<GameVersionStamp> running = Optional.of(new GameVersionStamp("26.2", 4_820));

        assertNotice(GameVersionNotice.Level.UNKNOWN, "before version tracking", Optional.empty(), running);
        assertNotice(GameVersionNotice.Level.MATCHED, "26.2", running, running);
        assertNotice(GameVersionNotice.Level.UPGRADE, "upgrade",
                Optional.of(new GameVersionStamp("26.1", 4_810)), running);
        assertNotice(GameVersionNotice.Level.DOWNGRADE, "may not open",
                Optional.of(new GameVersionStamp("26.3", 4_830)), running);
        assertNotice(GameVersionNotice.Level.UNKNOWN, "26.2", running, Optional.empty());
    }

    private static void assertNotice(GameVersionNotice.Level level, String text,
            Optional<GameVersionStamp> backup, Optional<GameVersionStamp> running) {
        GameVersionNotice notice = GameVersionNotice.of(backup, running);
        assertEquals(level, notice.level());
        assertTrue(notice.message().contains(text), notice.message());
    }

    private static BackupResult result(BackupId backupId, DestinationResult... destinations) {
        return new BackupResult(backupId, WORLD_ID, List.of(destinations), Instant.EPOCH.plusSeconds(2));
    }

    private static BackupRow row(BackupId backupId, String label) {
        return row(backupId, label, DestinationResult.success(DestinationType.ZIP, "archive.zip"));
    }

    private static BackupRow row(BackupId backupId, String label, DestinationResult copy) {
        BackupManifest manifest = BackupManifest.create(
                backupId,
                WORLD_ID,
                "Fixture World",
                Optional.of(label),
                Instant.EPOCH.plusSeconds(1),
                BackupTrigger.MANUAL,
                1,
                10,
                1,
                "a".repeat(64),
                "b".repeat(64),
                Optional.empty());
        return BackupRow.from(new BackupRecord(manifest, result(backupId, copy)));
    }
}
