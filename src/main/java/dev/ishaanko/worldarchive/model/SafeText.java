package dev.ishaanko.worldarchive.model;

import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

// of and from redact; clean does not, for text that was redacted when it was made.
public final class SafeText {
    private static final String ELLIPSIS = "…";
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
        return of(message(unwrap(failure)), fallback, maxCodePoints);
    }

    // Java gives these two only the path as their message.
    private static String message(Throwable failure) {
        return switch (failure) {
            case AccessDeniedException denied when denied.getReason() == null ->
                    "Access was denied to " + denied.getMessage();
            case NoSuchFileException missing when missing.getReason() == null ->
                    "This file or folder does not exist: " + missing.getMessage();
            default -> failure.getMessage();
        };
    }

    public static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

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
