package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.model.ProgressListener;

public interface BackgroundReports {
    ExitReport exitStarted(Notice notice, Runnable cancel);

    void exitNotMade(Notice notice);

    void scheduledWarning(Notice notice);

    interface ExitReport extends ProgressListener {
        void finished(Notice notice);
    }
}
