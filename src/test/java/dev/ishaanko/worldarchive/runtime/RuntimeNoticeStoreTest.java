package dev.ishaanko.worldarchive.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RuntimeNoticeStoreTest {
    @TempDir
    Path folder;

    @Test
    void aKeptNoticeIsShownOnceAfterARestartAndSurvivesADisplayThatFails() throws IOException {
        Path file = folder.resolve("worldarchive/last-background-warning.txt");
        new RuntimeNoticeStore(file).keep(BackgroundNotices.exitNotMade("The drive is full"));
        RuntimeNoticeStore afterRestart = new RuntimeNoticeStore(file);

        assertThrows(IllegalStateException.class, () -> afterRestart.showKept(notice -> {
            throw new IllegalStateException("The toast could not be shown");
        }));
        List<Notice> shown = new ArrayList<>();
        afterRestart.showKept(shown::add);
        afterRestart.showKept(shown::add);

        assertEquals(List.of(BackgroundNotices.exitNotMade("The drive is full")), shown);
    }

    /** A reason can hold a path, and each character of a path can take four bytes. */
    @Test
    void theLongestReasonIsKeptWhole() throws IOException {
        RuntimeNoticeStore store = new RuntimeNoticeStore(folder.resolve("notice.txt"));
        Notice longest = BackgroundNotices.exitNotMade("\uD83D\uDE00".repeat(300));

        store.keep(longest);

        List<Notice> shown = new ArrayList<>();
        store.showKept(shown::add);
        assertEquals(List.of(longest), shown);
        assertEquals(List.of("\uD83D\uDE00".repeat(300)), longest.arguments());
    }

    @Test
    void aNoticeThatWasNotShownYetIsNotReplaced() throws IOException {
        RuntimeNoticeStore store = new RuntimeNoticeStore(folder.resolve("notice.txt"));

        store.keep(BackgroundNotices.exitInterrupted());
        store.keep(BackgroundNotices.workInterrupted());

        List<Notice> shown = new ArrayList<>();
        store.showKept(shown::add);
        assertEquals(List.of(BackgroundNotices.exitInterrupted()), shown);
    }
}
