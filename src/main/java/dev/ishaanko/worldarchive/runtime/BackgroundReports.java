package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.model.ProgressListener;

/** Tells the player about backups nobody watches on a screen; called from worker and server threads. */
public interface BackgroundReports {
    ExitReport exitStarted(Runnable cancel);

    void exitNotMade(Notice notice);

    void scheduledWarning(Notice notice);

    interface ExitReport extends ProgressListener {
        void finished(Notice notice);
    }
}
