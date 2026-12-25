package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.SafeText;
import java.io.IOException;

/** The copies are complete, but the catalog could not record them. */
public final class BackupNotListedException extends IOException {
    BackupNotListedException(IOException cause) {
        super("The backup was saved, but WorldArchive could not add it to its backup list."
                + " It appears there after the game restarts. Reason: " + SafeText.from(cause, "none was given", 300), cause);
    }
}
