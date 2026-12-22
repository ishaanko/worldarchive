package dev.ishaanko.worldarchive.ui.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.OperationId;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.management.CleanupItem;
import dev.ishaanko.worldarchive.storage.management.CleanupPlan;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** What these selections hold is what gets deleted. */
class SelectionTest {
    private static final BackupId A = BackupId.parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1");
    private static final BackupId B = BackupId.parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa2");
    private static final BackupId C = BackupId.parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa3");
    private static final BackupId D = BackupId.parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa4");
    private static final List<BackupId> PAGE = List.of(A, B, C, D);

    @Test
    void clicksSelectToggleAndExtendFromTheLastClickOnThePage() {
        BackupSelection selection = new BackupSelection();
        selection.click(A, BackupSelection.Click.SELECT, PAGE);
        selection.click(C, BackupSelection.Click.TOGGLE, PAGE);
        assertEquals(Set.of(A, C), selected(selection));
        selection.click(A, BackupSelection.Click.TOGGLE, PAGE);
        assertEquals(Set.of(C), selected(selection));
        selection.click(D, BackupSelection.Click.SELECT, PAGE);
        selection.click(B, BackupSelection.Click.EXTEND, PAGE);
        assertEquals(Set.of(B, C, D), selected(selection));
        selection.click(A, BackupSelection.Click.EXTEND, List.of(A, B));
        assertEquals(Set.of(A, B, C, D), selected(selection), "a start on another page adds only the click");
    }

    @Test
    void selectAllAndReloadsNeverKeepBackupsThePlayerCannotSee() {
        BackupSelection selection = new BackupSelection();
        selection.click(D, BackupSelection.Click.SELECT, PAGE);

        selection.selectAllOrClear(List.of(A, B));
        assertEquals(Set.of(A, B), selected(selection));
        assertTrue(selection.coversAll(List.of(A, B)));
        selection.selectAllOrClear(List.of(A, B));
        assertEquals(Set.of(), selected(selection));
        assertFalse(selection.coversAll(List.of()));

        selection.click(B, BackupSelection.Click.SELECT, PAGE);
        selection.click(A, BackupSelection.Click.TOGGLE, PAGE);
        selection.retain(Set.of(B, C, D));
        assertEquals(Set.of(B), selected(selection));
        selection.click(D, BackupSelection.Click.EXTEND, List.of(B, C, D));
        assertEquals(Set.of(D), selected(selection), "the range start went with its backup");
    }

    @Test
    void cleanupGivesUpProtectedGitCopiesTogetherAndSaysWhetherTheLimitIsReached() {
        CleanupSelection selection = new CleanupSelection(plan(60, true));
        assertEquals(Set.of(A, B, C), selection.selected());
        assertEquals(75, selection.freedBytes());
        assertEquals(CleanupSelection.Coverage.REACHES_TARGET, selection.coverage());

        selection.toggle(A);
        assertEquals(Set.of(C), selection.selected());
        assertEquals(CleanupSelection.Coverage.SELECT_MORE, selection.coverage());
        selection.toggle(C);
        selection.toggle(B);
        assertEquals(Set.of(A, B), selection.selected());
        assertEquals(CleanupSelection.Coverage.REST_PROTECTED, new CleanupSelection(plan(10, false)).coverage());
    }

    private static Set<BackupId> selected(BackupSelection selection) {
        Set<BackupId> selected = Stream.of(A, B, C, D).filter(selection::contains).collect(Collectors.toSet());
        assertEquals(selected.size(), selection.size());
        return selected;
    }

    // 100 bytes used: the protected A and B share Git history, C is a ZIP, D is the safety floor.
    private static CleanupPlan plan(long targetBytes, boolean targetReachable) {
        return new CleanupPlan(OperationId.create(), WorldId.create(), Instant.EPOCH.plusSeconds(900), 100,
                targetBytes, List.of(git(A, 30), git(B, 20), zip(C, 25)), Set.of(A, B, D), D, targetReachable,
                "fingerprint");
    }

    private static CleanupItem git(BackupId backupId, long bytes) {
        return new CleanupItem(backupId, Instant.EPOCH, Optional.empty(), 1,
                Optional.of("refs/worldarchive/" + backupId), Optional.empty(), bytes, 0, false);
    }

    private static CleanupItem zip(BackupId backupId, long bytes) {
        return new CleanupItem(backupId, Instant.EPOCH, Optional.empty(), 1,
                Optional.empty(), Optional.of(backupId + ".zip"), 0, bytes, true);
    }
}
