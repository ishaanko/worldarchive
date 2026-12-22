package dev.ishaanko.worldarchive.storage.git;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Describes a bucketed region file as it was captured and as a restore writes it; the text is a persisted format. */
record RegionIndex(String sourceSha256, long sourceSize, String storedSha256, long storedSize) {
    static final int MAXIMUM_BYTES = 1_024;
    private static final String HEADER = "worldarchive-region-v1";
    private static final Pattern CANONICAL = Pattern.compile(
            "\\A" + HEADER + "\\n"
                    + "source-sha256 ([0-9a-f]{64})\\n"
                    + "source-size (0|[1-9][0-9]{0,18})\\n"
                    + "stored-sha256 ([0-9a-f]{64})\\n"
                    + "stored-size (0|[1-9][0-9]{0,18})\\n\\z");

    byte[] encode() {
        return (HEADER + "\n"
                + "source-sha256 " + sourceSha256 + "\n"
                + "source-size " + sourceSize + "\n"
                + "stored-sha256 " + storedSha256 + "\n"
                + "stored-size " + storedSize + "\n").getBytes(StandardCharsets.UTF_8);
    }

    static RegionIndex decode(byte[] bytes) throws GitStorageException {
        if (bytes.length >= MAXIMUM_BYTES) {
            throw malformed();
        }
        Matcher matcher = CANONICAL.matcher(new String(bytes, StandardCharsets.UTF_8));
        if (!matcher.matches()) {
            throw malformed();
        }
        try {
            return new RegionIndex(matcher.group(1), Long.parseLong(matcher.group(2)),
                    matcher.group(3), Long.parseLong(matcher.group(4)));
        } catch (NumberFormatException exception) {
            throw new GitStorageException("The snapshot holds a region index with an impossible size", exception);
        }
    }

    private static GitStorageException malformed() {
        return new GitStorageException("The snapshot holds a malformed region index; the snapshot is damaged");
    }
}
