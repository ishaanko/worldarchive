package dev.ishaanko.worldarchive.storage.git;

import java.io.IOException;
import java.time.Duration;

public final class GitCommandTimeoutException extends IOException {
    private static final String OPENING = "Git made no progress for ";

    public GitCommandTimeoutException(Duration idleLimit) {
        super(OPENING + describe(idleLimit)
                + " and was stopped. Check the network connection, or try again later: the server may have asked Git"
                + " to wait.");
    }

    /** Whether a result's message, which is all that is left of the exception there, reports this timeout. */
    public static boolean isReasonOf(String message) {
        return message.contains(OPENING);
    }

    private static String describe(Duration limit) {
        long seconds = Math.max(1, limit.toSeconds());
        if (seconds % 60 == 0) {
            long minutes = seconds / 60;
            return minutes == 1 ? "1 minute" : minutes + " minutes";
        }
        return seconds == 1 ? "1 second" : seconds + " seconds";
    }
}
