package dev.ishaanko.worldarchive.settings;

import java.nio.file.Path;
import java.util.List;

public sealed interface WorldNotice {
    record CopyGotOwnIdentity(Path copy, Path original) implements WorldNotice {
    }

    // None of the folders is the one the settings know, so none is added until the player opens one.
    record SharedIdentity(List<Path> folders) implements WorldNotice {
    }

    record IdentityReplaced(Path folder) implements WorldNotice {
    }

    record IdentityUnreadable(Path folder, String reason) implements WorldNotice {
    }
}
