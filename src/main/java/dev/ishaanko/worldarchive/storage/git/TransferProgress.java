package dev.ishaanko.worldarchive.storage.git;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// On a dead connection Git LFS gives up a transfer after 30 seconds, starts it again and rewrites its progress line,
// so its output never stops. Only a new object count, or an object that keeps moving, shows that anything arrives.
final class TransferProgress {
    private static final Pattern LFS_LINE =
            Pattern.compile("(?:Up|Down)loading LFS objects: +\\d+% \\((\\d+/\\d+)\\).*");
    // A line of GIT_LFS_PROGRESS: "upload 17/40 32768/262144 region/r.0.0.mca", with 0 bytes when it starts again.
    private static final Pattern TRANSFER = Pattern.compile("[a-z]+ \\d+/\\d+ (\\d+)/(\\d+) (.+)");
    // The buffers of a dead connection still take the first bytes of an object at once.
    private static final int BURSTS_PER_LIMIT = 30;
    private final long burstNanos;
    private final Map<String, Long> transferStarts = new HashMap<>();
    private String objectCount = "";

    TransferProgress(Duration idleLimit) {
        burstNanos = idleLimit.toNanos() / BURSTS_PER_LIMIT;
    }

    // Both texts hold only what was written since the last call, so a line of transfers can be cut.
    boolean advanced(String output, String transfers, long now) {
        boolean advanced = false;
        for (String line : output.split("[\r\n]+")) {
            Matcher lfs = LFS_LINE.matcher(line);
            if (!lfs.matches()) {
                advanced |= !line.isBlank();
            } else if (!lfs.group(1).equals(objectCount)) {
                objectCount = lfs.group(1);
                advanced = true;
            }
        }
        for (String line : transfers.split("\n")) {
            Matcher transfer = TRANSFER.matcher(line);
            if (!transfer.matches()) {
                continue;
            }
            String moved = transfer.group(1);
            String name = transfer.group(3);
            boolean startsAgain = moved.equals("0");
            if (!startsAgain) {
                advanced |= now - transferStarts.computeIfAbsent(name, _ -> now) > burstNanos;
            }
            // After a complete object, another version of the same file may follow under its name.
            if (startsAgain || moved.equals(transfer.group(2))) {
                transferStarts.remove(name);
            }
        }
        return advanced;
    }
}
