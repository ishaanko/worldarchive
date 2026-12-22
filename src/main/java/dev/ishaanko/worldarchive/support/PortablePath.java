package dev.ishaanko.worldarchive.support;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * Relative {@code /}-separated paths that every backup format can store and that Windows, macOS and Linux can all
 * restore. Every rejection is an {@link IllegalArgumentException} that names the path.
 */
public final class PortablePath {
    public static final int MAXIMUM_PATH_BYTES = 4_096;
    public static final int MAXIMUM_SEGMENT_BYTES = 255;
    private static final Set<String> WINDOWS_DEVICES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");
    private static final String WINDOWS_RESERVED = "<>:\"|?*";

    private PortablePath() {
    }

    public static String validate(String path) {
        if (path.isEmpty()) {
            throw new IllegalArgumentException("Path is empty");
        }
        if (path.endsWith("/")) {
            throw rejected(path, "ends with a slash");
        }
        boolean drivePrefix = path.length() >= 2 && Character.isLetter(path.charAt(0)) && path.charAt(1) == ':';
        if (path.startsWith("/") || drivePrefix) {
            throw rejected(path, "is absolute");
        }
        if (path.indexOf('\\') >= 0) {
            throw rejected(path, "contains a backslash");
        }
        if (path.getBytes(StandardCharsets.UTF_8).length > MAXIMUM_PATH_BYTES) {
            throw rejected(path, "is longer than " + MAXIMUM_PATH_BYTES + " bytes");
        }
        for (String segment : path.split("/", -1)) {
            requirePortableSegment(path, segment);
        }
        return path;
    }

    /** A ZIP directory entry such as {@code region/}; returns it without the slash. */
    public static String validateDirectoryEntry(String entry) {
        if (!entry.endsWith("/")) {
            throw rejected(entry, "is a directory entry without a trailing slash");
        }
        return validate(entry.substring(0, entry.length() - 1));
    }

    public static String fromRelativePath(Path relative) {
        return validate(StreamSupport.stream(relative.spliterator(), false)
                .map(Path::toString)
                .collect(Collectors.joining("/")));
    }

    /** Equal for two paths that collide on a file system that ignores case or Unicode normalization. */
    public static String collisionKey(String path) {
        return Normalizer.normalize(validate(path), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    public static Path resolveInside(Path root, String path) {
        Path result = root;
        for (String segment : validate(path).split("/")) {
            result = result.resolve(segment);
        }
        result = result.normalize();
        if (result.equals(root) || !result.startsWith(root)) {
            throw rejected(path, "escapes its folder");
        }
        return result;
    }

    /** A Git snapshot tree also refuses {@code .git} at any depth and its own names at the root, without case. */
    public static String requireGitSafe(String path, Set<String> internalRootNames) {
        String[] segments = validate(path).split("/");
        for (String segment : segments) {
            if (segment.equalsIgnoreCase(".git")) {
                throw rejected(path, "contains a .git folder, which Git cannot store");
            }
        }
        if (internalRootNames.stream().anyMatch(segments[0]::equalsIgnoreCase)) {
            throw rejected(path, "uses a name that WorldArchive keeps for itself");
        }
        return path;
    }

    private static void requirePortableSegment(String path, String segment) {
        if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
            throw rejected(path, "has an empty, '.' or '..' segment");
        }
        if (segment.getBytes(StandardCharsets.UTF_8).length > MAXIMUM_SEGMENT_BYTES) {
            throw rejected(path, "has a name longer than " + MAXIMUM_SEGMENT_BYTES + " bytes");
        }
        if (segment.endsWith(".") || segment.endsWith(" ")) {
            throw rejected(path, "has a name that ends with a dot or a space");
        }
        if (segment.chars().anyMatch(character -> WINDOWS_RESERVED.indexOf(character) >= 0)) {
            throw rejected(path, "contains one of the characters " + WINDOWS_RESERVED);
        }
        if (segment.chars().anyMatch(Character::isISOControl)) {
            throw rejected(path, "contains a control character");
        }
        if (segment.indexOf('\uFFFD') >= 0) {
            throw rejected(path, "contains a character that could not be decoded");
        }
        if (isWindowsDeviceName(segment)) {
            throw rejected(path, "uses the Windows device name " + stem(segment));
        }
    }

    /** Windows cannot create {@code CON} or {@code lpt1.txt}: the name up to its first dot counts. */
    public static boolean isWindowsDeviceName(String name) {
        return WINDOWS_DEVICES.contains(stem(name));
    }

    private static String stem(String name) {
        return name.split("\\.", 2)[0].toUpperCase(Locale.ROOT);
    }

    private static IllegalArgumentException rejected(String path, String reason) {
        return new IllegalArgumentException("Path \"" + path + "\" " + reason);
    }
}
