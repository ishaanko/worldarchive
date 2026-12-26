package dev.ishaanko.worldarchive.recovery;

import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.storage.git.GitCommandTimeoutException;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The uploads of one Sync that got no answer. The time limit of each is minutes long, so after two in a row the
 * remaining backups do not wait for the remote as well.
 */
final class RemoteSilence {
    private int waits;
    private Optional<String> message = Optional.empty();
    private boolean signInAsked;

    void observe(DestinationResult upload) {
        if (upload.message().filter(GitCommandTimeoutException::isReasonOf).isPresent()) {
            waits++;
            message = upload.message();
        } else {
            answered();
        }
    }

    void answered() {
        waits = 0;
    }

    /** The one sign-in window of this Sync, or nothing once a backup asked for it. */
    Optional<Consumer<String>> signIn(Consumer<String> progress) {
        return signInAsked ? Optional.empty() : Optional.of(text -> {
            signInAsked = true;
            progress.accept(text);
        });
    }

    /** What to tell about each remaining backup, or nothing while the remote is worth asking. */
    Optional<String> message() {
        return waits < 2 ? Optional.empty() : message;
    }
}
