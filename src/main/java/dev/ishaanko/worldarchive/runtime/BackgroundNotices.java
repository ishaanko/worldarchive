package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import java.util.List;
import java.util.Optional;

/** What the player reads about world-exit and scheduled backups. */
public final class BackgroundNotices {
    private static final int REASON_LIMIT = 200;

    private BackgroundNotices() {
    }

    public static Notice exitStarted() {
        return notice(Notice.Severity.WARNING, "screen.worldarchive.notice.exit_started");
    }

    public static Notice exitOutcome(BackupResult result, Throwable failure) {
        if (AsyncTasks.isCancellation(failure)) {
            return notice(Notice.Severity.WARNING, "screen.worldarchive.notice.exit_cancelled");
        }
        if (failure != null) {
            return exitNotMade(reason(failure));
        }
        return switch (result.status()) {
            case SUCCESS -> notice(Notice.Severity.SUCCESS, "screen.worldarchive.notice.exit_done");
            case PARTIAL_SUCCESS -> notice(Notice.Severity.WARNING, "screen.worldarchive.notice.exit_warnings");
            case FAILED -> notice(Notice.Severity.ERROR, "screen.worldarchive.notice.exit_failed");
            case SKIPPED -> notice(Notice.Severity.WARNING, "screen.worldarchive.notice.exit_skipped");
        };
    }

    public static Notice exitNotMade(String reason) {
        return new Notice(Notice.Severity.ERROR, "screen.worldarchive.notice.exit_not_made",
                List.of(SafeText.clean(reason, REASON_LIMIT)));
    }

    public static Notice saveMissing() {
        return notice(Notice.Severity.ERROR, "screen.worldarchive.notice.save_missing");
    }

    public static Notice exitInterrupted() {
        return notice(Notice.Severity.ERROR, "screen.worldarchive.notice.exit_interrupted");
    }

    public static Notice workInterrupted() {
        return notice(Notice.Severity.WARNING, "screen.worldarchive.notice.work_interrupted");
    }

    public static Optional<Notice> scheduledOutcome(BackupResult result, Throwable failure) {
        if (AsyncTasks.isCancellation(failure)) {
            return Optional.empty();
        }
        if (failure != null) {
            return Optional.of(scheduledNotMade(reason(failure)));
        }
        return switch (result.status()) {
            case SUCCESS, SKIPPED -> Optional.empty();
            case PARTIAL_SUCCESS -> Optional.of(notice(Notice.Severity.WARNING, "screen.worldarchive.notice.scheduled_warnings"));
            case FAILED -> Optional.of(notice(Notice.Severity.WARNING, "screen.worldarchive.notice.scheduled_failed"));
        };
    }

    public static Notice scheduledNotMade(String reason) {
        return new Notice(Notice.Severity.WARNING, "screen.worldarchive.notice.scheduled_not_made",
                List.of(SafeText.clean(reason, REASON_LIMIT)));
    }

    private static String reason(Throwable failure) {
        return SafeText.from(failure, "no reason was given", REASON_LIMIT);
    }

    private static Notice notice(Notice.Severity severity, String key) {
        return new Notice(severity, key, List.of());
    }
}
