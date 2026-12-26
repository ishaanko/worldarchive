package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.core.BackupNotListedException;
import dev.ishaanko.worldarchive.core.FileSystemBackupCaptureFactory.DamagedCopyException;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

public final class BackgroundNotices {
    private static final int REASON_LIMIT = 300;

    private BackgroundNotices() {
    }

    public static Notice exitStarted() {
        return notice(Notice.Severity.WARNING, "screen.worldarchive.notice.exit_started");
    }

    public static Notice finishDone(String worldName) {
        return new Notice(Notice.Severity.SUCCESS, "screen.worldarchive.notice.finish_done", List.of(worldName));
    }

    static Notice finishOutcome(String worldName, BackupResult result, Throwable failure) {
        if (failure instanceof DamagedCopyException) {
            return exitInterrupted();
        }
        Notice outcome = exitOutcome(result, failure);
        return outcome.severity() == Notice.Severity.SUCCESS ? finishDone(worldName) : outcome;
    }

    static Notice exitWarnings() {
        return notice(Notice.Severity.WARNING, "screen.worldarchive.notice.exit_warnings");
    }

    public static Notice exitOutcome(BackupResult result, Throwable failure) {
        if (AsyncTasks.isCancellation(failure)) {
            return notice(Notice.Severity.WARNING, "screen.worldarchive.notice.exit_cancelled");
        }
        if (failure != null) {
            return notListed(failure).orElseGet(() -> exitNotMade(reason(failure)));
        }
        return switch (result.status()) {
            case SUCCESS -> notice(Notice.Severity.SUCCESS, "screen.worldarchive.notice.exit_done");
            case PARTIAL_SUCCESS -> exitWarnings();
            case FAILED -> exitNotMade(reasons(result));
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
            return notListed(failure).or(() -> Optional.of(scheduledNotMade(reason(failure))));
        }
        return switch (result.status()) {
            case SUCCESS, SKIPPED -> Optional.empty();
            case PARTIAL_SUCCESS -> Optional.of(notice(Notice.Severity.WARNING, "screen.worldarchive.notice.scheduled_warnings"));
            case FAILED -> Optional.of(scheduledNotMade(reasons(result)));
        };
    }

    public static Notice scheduledNotMade(String reason) {
        return new Notice(Notice.Severity.WARNING, "screen.worldarchive.notice.scheduled_not_made",
                List.of(SafeText.clean(reason, REASON_LIMIT)));
    }

    private static Optional<Notice> notListed(Throwable failure) {
        return SafeText.unwrap(failure) instanceof BackupNotListedException
                ? Optional.of(new Notice(Notice.Severity.WARNING, "screen.worldarchive.notice.not_listed",
                        List.of(reason(failure))))
                : Optional.empty();
    }

    // A backup without any copy is not in the list, so the notice is the only place that says why.
    private static String reasons(BackupResult result) {
        return result.destinations().stream()
                .flatMap(destination -> destination.message().map(why -> destination.destination() + ": " + why).stream())
                .collect(Collectors.joining(" "));
    }

    private static String reason(Throwable failure) {
        return SafeText.from(failure, "no reason was given", REASON_LIMIT);
    }

    private static Notice notice(Notice.Severity severity, String key) {
        return new Notice(severity, key, List.of());
    }
}
