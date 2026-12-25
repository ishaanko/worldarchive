package dev.ishaanko.worldarchive.core;

import java.io.IOException;

/** The private copy of an earlier game no longer holds what was captured, so no backup may be made from it. */
public final class DamagedCopyException extends IOException {
    DamagedCopyException(String path) {
        super("The copy of the world is damaged: " + path);
    }
}
