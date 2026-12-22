package dev.ishaanko.worldarchive.core;

import java.io.IOException;

public final class CaptureChangedException extends IOException {
    CaptureChangedException(String message) {
        super(message);
    }
}
