package dev.ishaanko.worldarchive.model;

import java.util.Objects;
import java.util.regex.Pattern;

public final class SensitiveDataRedactor {
    public static final String REDACTED = "[REDACTED]";
    private static final int MAXIMUM_SCANNED_LENGTH = 2_048;
    private static final Pattern URL_USER_INFO = Pattern.compile(
            "(?i)([a-z][a-z0-9+.-]*://)([^\\s/@]+@)");
    private static final Pattern AUTHORIZATION = Pattern.compile(
            "(?i)(Bearer|Basic)(\\s+)[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern SENSITIVE_ASSIGNMENT = Pattern.compile(
            "(?i)(password|passwd|access[_-]?token|refresh[_-]?token|token|secret|"
                    + "api[_-]?key|credential)(\\s*[=:]\\s*)([^\\s&;,]+)");
    private static final Pattern KNOWN_TOKEN = Pattern.compile(
            "(?i)(?:github_pat_[A-Za-z0-9_]{20,}|gh[pousr]_[A-Za-z0-9]{20,}|"
                    + "glpat-[A-Za-z0-9_-]{20,}|sk-[A-Za-z0-9_-]{20,}|"
                    + "xox[baprs]-[A-Za-z0-9-]{10,}|ya29\\.[A-Za-z0-9_-]{20,}|"
                    + "(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}|"
                    + "AKIA[A-Z0-9]{16}|AIza[A-Za-z0-9_-]{30,})");
    private static final Pattern JSON_WEB_TOKEN = Pattern.compile(
            "eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");
    // The escape must be well formed, so plain text such as "Task100% Done" is left alone.
    private static final Pattern ENCODED_CREDENTIAL_HINT = Pattern.compile(
            "(?i)(?:gh[pousr]|github|glpat|xox[baprs]|ya29|password|passwd|token|secret|"
                    + "credential|api[_-]?key|bearer|basic|sk|rk|AKIA)[A-Za-z0-9._-]{0,16}"
                    + "%[0-9A-Fa-f]{2}");

    private SensitiveDataRedactor() {
    }

    public static String redact(String value) {
        if (value.length() > MAXIMUM_SCANNED_LENGTH) {
            return REDACTED;
        }
        String direct = redactDirect(value);
        // Every round that changes the text shortens it, so this ends.
        for (String decoded = direct; ; ) {
            if (ENCODED_CREDENTIAL_HINT.matcher(decoded).find()) {
                return REDACTED;
            }
            String next = decodeValidPercentEscapes(decoded);
            if (next.equals(decoded)) {
                return direct;
            }
            if (!redactDirect(next).equals(next)) {
                return REDACTED;
            }
            decoded = next;
        }
    }

    public static boolean containsSensitiveData(String value) {
        return !value.equals(redact(value));
    }

    private static String redactDirect(String value) {
        String redacted = URL_USER_INFO.matcher(value).replaceAll("$1" + REDACTED + "@");
        redacted = AUTHORIZATION.matcher(redacted).replaceAll("$1$2" + REDACTED);
        redacted = SENSITIVE_ASSIGNMENT.matcher(redacted).replaceAll("$1$2" + REDACTED);
        redacted = KNOWN_TOKEN.matcher(redacted).replaceAll(REDACTED);
        return JSON_WEB_TOKEN.matcher(redacted).replaceAll(REDACTED);
    }

    private static String decodeValidPercentEscapes(String value) {
        StringBuilder decoded = null;
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (current == '%' && index + 2 < value.length()) {
                int high = Character.digit(value.charAt(index + 1), 16);
                int low = Character.digit(value.charAt(index + 2), 16);
                if (high >= 0 && low >= 0) {
                    if (decoded == null) {
                        decoded = new StringBuilder(value.length());
                        decoded.append(value, 0, index);
                    }
                    decoded.append((char) ((high << 4) | low));
                    index += 2;
                    continue;
                }
            }
            if (decoded != null) {
                decoded.append(current);
            }
        }
        return decoded == null ? value : decoded.toString();
    }
}
