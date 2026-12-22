package dev.ishaanko.worldarchive.model;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Sanitizes text for players and logs. {@link #of} and {@link #from} redact secrets and belong where a message is
 * created; {@link #clean} does not, for text that was redacted when it was made.
 */
public final class SafeText {
    private static final String ELLIPSIS = "…";
    // The redactor replaces longer text wholesale, and callers keep far less than this.
    private static final int REDACTION_WINDOW = 2_048;

    private SafeText() {
    }

    public static String of(String text, String fallback, int maxCodePoints) {
        if (text == null) {
            return fallback;
        }
        String window = text.length() > REDACTION_WINDOW ? text.substring(0, REDACTION_WINDOW) : text;
        String safe = clean(SensitiveDataRedactor.redact(window), maxCodePoints);
        return safe.isEmpty() ? fallback : safe;
    }

    public static String from(Throwable failure, String fallback, int maxCodePoints) {
        return of(unwrap(failure).getMessage(), fallback, maxCodePoints);
    }

    public static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** One line without invisible characters, cut with an ellipsis; may be empty. */
    public static String clean(String text, int maxCodePoints) {
        StringBuilder cleaned = new StringBuilder(text.length());
        text.codePoints().forEach(codePoint -> appendClean(cleaned, codePoint));
        String trimmed = cleaned.toString().strip();
        if (trimmed.codePointCount(0, trimmed.length()) <= maxCodePoints) {
            return trimmed;
        }
        int end = trimmed.offsetByCodePoints(0, maxCodePoints - 1);
        return trimmed.substring(0, end).stripTrailing() + ELLIPSIS;
    }

    private static void appendClean(StringBuilder cleaned, int codePoint) {
        int type = Character.getType(codePoint);
        if (type == Character.FORMAT) {
            return;
        }
        if (Character.isWhitespace(codePoint)
                || Character.isISOControl(codePoint)
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR) {
            if (!cleaned.isEmpty() && cleaned.charAt(cleaned.length() - 1) != ' ') {
                cleaned.append(' ');
            }
            return;
        }
        cleaned.appendCodePoint(type == Character.SURROGATE ? '\uFFFD' : codePoint);
    }

    /** For text stored as it is: not blank, bounded in UTF-16 units, no control characters, valid Unicode. */
    public static String require(String text, String name, int maxLength) {
        if (text.isBlank() || text.length() > maxLength) {
            throw new IllegalArgumentException(name + " must contain between 1 and " + maxLength + " characters");
        }
        if (text.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(name + " must not contain control characters");
        }
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw new IllegalArgumentException(name + " must contain valid Unicode text");
        }
        return text;
    }
}
