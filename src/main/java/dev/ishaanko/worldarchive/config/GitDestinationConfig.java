package dev.ishaanko.worldarchive.config;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

public record GitDestinationConfig(
        boolean enabled,
        Optional<Path> repository,
        String remoteName,
        DestinationTriggerConfig triggers,
        List<String> lfsPatterns,
        RemoteUpload remoteUpload) {
    public static final String DEFAULT_REMOTE_NAME = "origin";
    public static final List<String> DEFAULT_LFS_PATTERNS =
            List.of("*.mca", "*.mcr", "*.dat", "*.dat_old", "*.nbt", "*.zip");
    private static final Pattern REMOTE_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final int MAXIMUM_LFS_PATTERNS = 128;
    private static final int MAXIMUM_LFS_PATTERN_LENGTH = 256;

    public GitDestinationConfig {
        repository = repository.map(path -> path.toAbsolutePath().normalize());
        validateRemoteName(remoteName);
        lfsPatterns = validateLfsPatterns(lfsPatterns);
    }

    public static GitDestinationConfig defaults() {
        return new GitDestinationConfig(
                true,
                Optional.empty(),
                DEFAULT_REMOTE_NAME,
                DestinationTriggerConfig.defaults(),
                DEFAULT_LFS_PATTERNS,
                RemoteUpload.EVERY_BACKUP);
    }

    public GitDestinationConfig withRepository(Optional<Path> repository) {
        return new GitDestinationConfig(enabled, repository, remoteName, triggers, lfsPatterns, remoteUpload);
    }

    public static String validateRemoteName(String remoteName) {
        if (!REMOTE_NAME.matcher(remoteName).matches()
                || remoteName.startsWith("-")
                || remoteName.equals(".")
                || remoteName.equals("..")) {
            throw new IllegalArgumentException(
                    "Git remote name must be 1 to 64 letters, digits, dots, dashes, or underscores, "
                            + "and start with a letter or digit, such as origin");
        }
        return remoteName;
    }

    public static List<String> validateLfsPatterns(List<String> patterns) {
        if (patterns.isEmpty() || patterns.size() > MAXIMUM_LFS_PATTERNS) {
            throw new IllegalArgumentException("At least one and no more than 128 LFS patterns are required");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String pattern : patterns) {
            if (isUnsafeLfsPattern(pattern)) {
                throw new IllegalArgumentException("Git LFS pattern " + pattern + " is not allowed: use patterns such as *.mca, "
                        + "up to 256 characters, without spaces, backslashes, .., or a leading ! or -");
            }
            if (!unique.add(pattern)) {
                throw new IllegalArgumentException("Duplicate Git LFS pattern: " + pattern);
            }
        }
        return List.copyOf(unique);
    }

    private static boolean isUnsafeLfsPattern(String pattern) {
        return pattern.isBlank()
                || pattern.length() > MAXIMUM_LFS_PATTERN_LENGTH
                || pattern.startsWith("!")
                || pattern.startsWith("-")
                || pattern.contains("\\")
                || pattern.contains("..")
                || pattern.chars().anyMatch(character ->
                        Character.isWhitespace(character) || Character.isISOControl(character));
    }
}
