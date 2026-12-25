package dev.ishaanko.worldarchive.storage.git;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

/** What Git LFS 3.7.1 writes on a line of 20 KB/s, second by second, against the real limit of 5 minutes. */
class TransferProgressTest {
    private static final int LIMIT = 300;
    private static final int OBJECT = 262_144;

    /**
     * The buffers take each object for 60 seconds, and 30 seconds later Git LFS gives it up and tries the next. The
     * object that arrived before shows in the count only later.
     */
    @Test
    void anObjectThatOnlyFillsTheBuffersOfADeadConnectionDoesNotExtendTheWait() {
        int silence = longestWait(500, second -> {
            String start = "upload " + (second / 90 + 1) + "/40 ";
            String object = "/" + OBJECT + " region/r." + second / 90 + ".0.mca\n";
            int step = second % 90;
            if (step == 89) {
                return start + 0 + object;
            }
            return step > 60 ? "" : start + (OBJECT - 60 + step) + object;
        }, second -> second < 250 ? "0/40" : "1/40");

        assertTrue(silence >= LIMIT, "waited only " + silence + " s without progress");
    }

    /** Every object goes over the line, which takes 100 seconds, but none is ever confirmed. */
    @Test
    void aServerThatTakesEverythingAndConfirmsNothingIsGivenUp() {
        int silence = longestWait(1_200, second -> {
            int step = second % 130;
            String object = "/" + OBJECT + " region/r." + second / 130 + ".0.mca\n";
            return step > 100 && step < 129 ? "" : "upload " + (second / 130 + 1) + "/40 "
                    + (step == 129 ? 0 : OBJECT - 100 + step) + object;
        }, _ -> "0/40");

        assertTrue(silence >= LIMIT, "waited only " + silence + " s without progress");
    }

    /** Git LFS shows the finished objects only after it started all of them. */
    @Test
    void objectsThatArriveCountBeforeGitLfsShowsThem() {
        int silence = longestWait(1_200, second -> second % 30 != 0 ? ""
                : "upload " + (second / 30 + 1) + "/40 262144/262144 region/r." + second / 30 + ".0.mca\n",
                _ -> "0/40");

        assertTrue(silence < LIMIT / 2, "waited " + silence + " s although objects arrived");
    }

    /** Git LFS names only objects that it sends; the ones that are already on the remote show in the count alone. */
    @Test
    void objectsThatTheRemoteAlreadyHasAreProgress() {
        int silence = longestWait(1_200, second -> second == 1
                ? "upload 1/9000 " + OBJECT + "/" + OBJECT + " region/r.0.0.mca\n" : "",
                second -> second / 20 * 100 + "/9000");

        assertTrue(silence < LIMIT / 2, "waited " + silence + " s although the remote answered");
    }

    /** For an HTTP error Git LFS writes the last line again instead of one with 0 bytes, and goes on with the next. */
    @Test
    void objectsThatTheServerRefusesDoNotExtendTheWait() {
        int silence = longestWait(1_200, second -> second % 20 % 15 != 0 ? ""
                : "upload " + (second / 20 + 1) + "/400 20480/20480 region/r." + second / 20 + ".0.mca\n",
                _ -> "0/400");

        assertTrue(silence >= LIMIT, "waited only " + silence + " s without progress");
    }

    /** After the cut the object needs longer than the limit to get as far as before. */
    @Test
    void aLargeObjectThatIsSentAgainAfterACutIsProgress() {
        int silence = longestWait(780, second -> second == 365 ? "upload 1/1 0/8388608 data/big map.dat\n"
                : "upload 1/1 " + (second < 365 ? second + 1 : second - 365) * 20_000 + "/8388608 data/big map.dat\n",
                _ -> "0/1");

        assertTrue(silence < LIMIT / 2, "waited " + silence + " s although the object moved");
    }

    /** The small object is refused at once, and the large one needs longer than any limit. */
    @Test
    void aLargeObjectIsStillProgressAfterAnotherOneWasRefused() {
        int silence = longestWait(1_200, second -> (second < 2 ? "upload 1/2 20480/20480 region/r.0.0.mca\n" : "")
                + "upload 2/2 " + (second + 1) * 20_000 + "/33554432 data/big map.dat\n", _ -> "0/2");

        assertTrue(silence < LIMIT / 2, "waited " + silence + " s although the object moved");
    }

    private static int longestWait(int seconds, IntFunction<String> transfers, IntFunction<String> count) {
        TransferProgress progress = new TransferProgress(Duration.ofSeconds(LIMIT));
        int longest = 0;
        int last = 0;
        for (int second = 0; second < seconds; second++) {
            String line = "Uploading LFS objects:   0% (" + count.apply(second) + "), " + second + " MB | 20 KB/s   \r";
            if (progress.advanced(line, transfers.apply(second), Duration.ofSeconds(second).toNanos())) {
                last = second;
            }
            longest = Math.max(longest, second - last);
        }
        return longest;
    }
}
