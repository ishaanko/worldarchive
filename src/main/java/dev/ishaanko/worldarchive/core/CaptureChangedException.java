package dev.ishaanko.worldarchive.core;

import java.io.IOException;

/** The world kept changing while it was copied; trying again later usually works, so the UI offers Retry. */
public final class CaptureChangedException extends IOException {
    CaptureChangedException(String message) {
        super(message);
    }
}
