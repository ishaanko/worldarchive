package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.time.LocalDate;
import java.util.Optional;

/** The folder name of a restored world copy: one folder that Windows, macOS and Linux can create. */
public final class RestoreName {
    private static final String UNSAFE_CHARACTERS = "<>:\"/\\|?*";
    private static final String SUFFIX = " - Restored ";
    private static final String COPY_SUFFIX = " Copy";

    private RestoreName() {
    }

    public enum Problem {
        BLANK("screen.worldarchive.restore.name_blank"),
        TOO_LONG("screen.worldarchive.restore.name_too_long"),
        ENDS_WITH_DOT_OR_SPACE("screen.worldarchive.restore.name_ends_with_dot"),
        UNSAFE_CHARACTER("screen.worldarchive.restore.name_unsafe"),
        RESERVED_BY_WINDOWS("screen.worldarchive.restore.name_reserved"),
        SAME_AS_ORIGINAL("screen.worldarchive.restore.name_same");

        private final String key;

        Problem(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    /** Names the backup's date so copies of different backups differ, and is never the original world's folder. */
    public static String suggest(String displayName, String originalFolder, LocalDate backupDate) {
        String dated = SUFFIX + backupDate;
        String world = replaceUnsafe(displayName);
        int room = RestoreBackupRequest.MAXIMUM_NAME_LENGTH - dated.length();
        String name = trimFolderName(world.substring(0, Math.min(world.length(), room)) + dated);
        if (name.isBlank()) {
            name = "Restored World";
        }
        if (name.length() > RestoreBackupRequest.MAXIMUM_NAME_LENGTH) {
            name = trimFolderName(name.substring(0, RestoreBackupRequest.MAXIMUM_NAME_LENGTH));
        }
        if (name.equalsIgnoreCase(originalFolder)) {
            int keep = Math.min(name.length(), RestoreBackupRequest.MAXIMUM_NAME_LENGTH - COPY_SUFFIX.length());
            name = name.substring(0, keep) + COPY_SUFFIX;
        }
        return name;
    }

    public static Optional<Problem> check(String name, String originalFolder) {
        if (name.isBlank()) {
            return Optional.of(Problem.BLANK);
        }
        if (name.length() > RestoreBackupRequest.MAXIMUM_NAME_LENGTH) {
            return Optional.of(Problem.TOO_LONG);
        }
        if (name.endsWith(".") || name.endsWith(" ")) {
            return Optional.of(Problem.ENDS_WITH_DOT_OR_SPACE);
        }
        if (name.chars().anyMatch(RestoreName::unsafe)) {
            return Optional.of(Problem.UNSAFE_CHARACTER);
        }
        if (PortablePath.isWindowsDeviceName(name)) {
            return Optional.of(Problem.RESERVED_BY_WINDOWS);
        }
        if (name.equalsIgnoreCase(originalFolder)) {
            return Optional.of(Problem.SAME_AS_ORIGINAL);
        }
        return Optional.empty();
    }

    private static boolean unsafe(int character) {
        return UNSAFE_CHARACTERS.indexOf(character) >= 0 || Character.isISOControl(character);
    }

    private static String replaceUnsafe(String name) {
        StringBuilder safe = new StringBuilder(name.length());
        name.chars().forEach(character -> safe.append(unsafe(character) ? '_' : (char) character));
        return safe.toString();
    }

    // Windows removes trailing dots and spaces from folder names.
    private static String trimFolderName(String name) {
        int end = name.length();
        while (end > 0 && (name.charAt(end - 1) == '.' || Character.isWhitespace(name.charAt(end - 1)))) {
            end--;
        }
        return name.substring(0, end).stripLeading();
    }
}
