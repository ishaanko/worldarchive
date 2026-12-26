package dev.ishaanko.worldarchive.ui.model;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupRecord;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.ImportSourceId;
import dev.ishaanko.worldarchive.model.SyncStatus;
import dev.ishaanko.worldarchive.model.VerificationStatus;
import dev.ishaanko.worldarchive.model.WorldId;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class BackupBrowserModelTest {
    private static final DestinationResult GIT = DestinationResult.success(DestinationType.GIT, "git");
    private static final DestinationResult ZIP = DestinationResult.success(DestinationType.ZIP, "archive.zip");
    private static final DestinationResult LOST = DestinationResult.failed(DestinationType.GIT, "failed");

    @Test
    void filtersSortsAndPages() {
        BackupRow oldest = row(1, "Zulu", 10, 1, GIT);
        BackupRow middle = row(2, "alpha", 30, 3, GIT);
        BackupRow newest = row(3, "Alpha", 20, 2, GIT);
        BackupRow unlabeled = row(4, null, 1, 0, ZIP);
        List<BackupRow> rows = List.of(oldest, middle, newest);

        assertEquals(List.of(newest, middle), BackupSort.NEWEST.apply(rows, " ALPHA "));
        assertEquals(List.of(oldest, middle, newest), BackupSort.OLDEST.apply(rows, ""));
        assertEquals(List.of(middle, newest, oldest), BackupSort.SIZE_DESCENDING.apply(rows, ""));
        assertEquals(List.of(middle, newest, oldest), BackupSort.CHANGED_FILES_DESCENDING.apply(rows, ""));
        assertEquals(List.of(newest, middle, oldest), BackupSort.LABEL.apply(rows, ""));
        // Triggers match as shown and IDs by prefix.
        assertEquals(List.of(unlabeled), BackupSort.NEWEST.apply(List.of(oldest, unlabeled), "world exit"));
        assertEquals(List.of(unlabeled), BackupSort.NEWEST.apply(List.of(oldest, unlabeled), "00000004"));

        Paging last = Paging.of(rows.size(), 2, 99);
        assertEquals(1, last.pageIndex());
        assertEquals(List.of(newest), last.slice(rows));
    }

    @Test
    void everyDisabledActionSaysWhy() {
        BackupRow one = row(1, "one", 10, 1, GIT);
        BackupRow two = row(2, "two", 10, 1, GIT);
        BackupRow gone = row(3, "gone", 10, 1, LOST);
        BackupRow zipOnly = row(4, "zip", 10, 1, ZIP);
        BackupBrowserCapabilities ready = capabilities(true, true, true, true);

        assertDisabled("no_remote", BackupAction.SYNC, capabilities(true, true, false, true), one);
        assertDisabled("no_selection", BackupAction.RESTORE, ready);
        assertDisabled("select_one", BackupAction.RESTORE, ready, one, two);
        assertDisabled("select_one", BackupAction.VERIFY, ready, one, two);
        assertDisabled("no_copy", BackupAction.RESTORE, ready, gone);
        assertDisabled("no_copy", BackupAction.DELETE, ready, one, gone);
        assertDisabled("no_git_copy", BackupAction.SYNC, ready, gone);
        assertDisabled("no_git_copy_many", BackupAction.SYNC, ready, one, zipOnly);
        assertDisabled("no_folder", BackupAction.OPEN_FOLDER, capabilities(true, true, true, false), one);
        assertDisabled("world_missing", BackupAction.CREATE, capabilities(false, false, true, true));
        assertEquals(Optional.of("screen.worldarchive.browser.create_world_off"),
                BackupAction.CREATE.disabledReason(capabilities(true, false, true, true), List.of()));
        for (BackupAction action : BackupAction.values()) {
            assertDisabled("busy", action, ready.withOperationInProgress(), one);
        }
        for (BackupAction action : List.of(BackupAction.DELETE, BackupAction.SYNC)) {
            assertEquals(Optional.empty(), action.disabledReason(ready, List.of(one, two)), action.name());
        }
        assertEquals(Optional.empty(), BackupAction.DELETE.disabledReason(ready, List.of(one, zipOnly)));
    }

    @Test
    void theDeletePromptNamesTheFirstBackupsAndCountsRemoteCopiesAndLabels() {
        List<BackupRow> rows = IntStream.range(0, 7)
                .mapToObj(index -> row(index + 1, index % 2 == 0 ? "Label" : null, 10, 1,
                        GIT.withSync(index == 0 ? SyncStatus.SYNCED : SyncStatus.PENDING)))
                .toList();

        DeletePrompt prompt = new DeletePrompt(rows);

        assertEquals(rows.subList(0, DeletePrompt.MAXIMUM_SHOWN), prompt.shown());
        assertEquals(2, prompt.more());
        assertEquals(7, prompt.count());
        assertEquals(4, prompt.labeled());
        assertEquals(3, new DeletePrompt(rows.subList(0, 3)).onRemote(), "rebuilt, and one of them synced again");
    }

    /** A delete removes a copy from the remote whatever the mark says; only a linked import never reaches it. */
    @Test
    void theDeletePromptCountsEveryCopyThatADeleteMayRemoveFromTheRemote() {
        DestinationResult linked = DestinationResult.externalSuccess(DestinationType.GIT, "linked",
                ImportSourceId.parse("cccccccc-cccc-cccc-cccc-cccccccccccc"), VerificationStatus.NOT_VERIFIED, SyncStatus.SYNCED);

        for (SyncStatus sync : SyncStatus.values()) {
            assertEquals(sync == SyncStatus.NOT_CONFIGURED ? 0 : 1, countedOnRemote(GIT.withSync(sync)), sync.name());
        }
        assertEquals(0, countedOnRemote(linked));
    }

    private static int countedOnRemote(DestinationResult copy) {
        return new DeletePrompt(List.of(row(1, null, 10, 1, copy))).onRemote();
    }

    private static void assertDisabled(
            String reason, BackupAction action, BackupBrowserCapabilities capabilities, BackupRow... selected) {
        assertEquals(Optional.of("screen.worldarchive.browser.disabled." + reason),
                action.disabledReason(capabilities, Stream.of(selected).toList()), action.name());
    }

    private static BackupBrowserCapabilities capabilities(
            boolean sourceAvailable, boolean createAllowed, boolean gitRemote, boolean folder) {
        Optional<BackupBrowserCapabilities.CreateBlock> block = createAllowed
                ? Optional.empty()
                : Optional.of(BackupBrowserCapabilities.CreateBlock.WORLD_OFF);
        return new BackupBrowserCapabilities(false, sourceAvailable, block, gitRemote, folder, Optional.empty());
    }

    /** A null label makes an unlabeled backup taken at world exit. */
    private static BackupRow row(int number, String label, long bytes, long changedFiles, DestinationResult copy) {
        BackupId id = BackupId.parse("0000000" + number + "-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        WorldId world = WorldId.parse("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        Instant createdAt = Instant.ofEpochSecond(number);
        BackupManifest manifest = BackupManifest.create(id, world, "My Base", Optional.ofNullable(label), createdAt,
                label == null ? BackupTrigger.WORLD_EXIT : BackupTrigger.MANUAL, 4, bytes, changedFiles,
                "a".repeat(64), "b".repeat(64), Optional.empty());
        BackupResult result = new BackupResult(id, world, List.of(copy), createdAt.plusSeconds(1));
        return BackupRow.from(new BackupRecord(manifest, result));
    }
}
