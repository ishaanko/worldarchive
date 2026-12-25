package dev.ishaanko.worldarchive.storage.git;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// On a dead connection Git LFS gives up a transfer after its activity timeout, starts it again and rewrites its
// progress line, so its output never stops, and the buffers take the first part of an object each time. Two things show
// progress. More objects are open than ever before: Git LFS opens another one only when one arrived or was taken back.
// Or one object moves for longer than buffers usually last. That can also be a server that takes everything and
// confirms nothing. So when an object was sent whole and taken back, and no other arrives within one limit, only an
// object that moves for longer than the limit still counts.
final class TransferProgress {
    private static final Pattern LFS_LINE =
            Pattern.compile("(?:Up|Down)loading LFS objects: +\\d+% \\((\\d+)/(\\d+)\\).*");
    // A line of GIT_LFS_PROGRESS: "upload 17/40 32768/262144 region/r.0.0.mca", with 0 bytes when it is taken back.
    // When the server refuses it, the last line comes a second time. Its number tells versions of one file apart.
    private static final Pattern TRANSFER = Pattern.compile("[a-z]+ (\\d+)/\\d+ (\\d+)/(\\d+) .+");
    // 75 seconds of 5 minutes.
    private static final int BUFFERS_PER_LIMIT = 4;
    private final long limitNanos;
    private final long bufferNanos;
    private final Map<String, Long> movingSince = new HashMap<>();
    private final Map<String, String> openBytes = new HashMap<>();
    private int mostOpen;
    private Long unconfirmedSince;
    private int mostAlreadyThere;
    private int shownTotal;

    TransferProgress(Duration idleLimit) {
        limitNanos = idleLimit.toNanos();
        bufferNanos = limitNanos / BUFFERS_PER_LIMIT;
    }

    // Both texts hold only what was written since the last call, so a line of transfers can be cut.
    boolean advanced(String output, String transfers, long now) {
        boolean advanced = false;
        for (String line : transfers.split("\n")) {
            Matcher transfer = TRANSFER.matcher(line);
            advanced |= transfer.matches() && moved(transfer, now);
        }
        for (String line : output.split("[\r\n]+")) {
            Matcher lfs = LFS_LINE.matcher(line);
            advanced |= lfs.matches() ? counted(lfs) : !line.isBlank();
        }
        return advanced;
    }

    private boolean moved(Matcher transfer, long now) {
        String object = transfer.group(1);
        String bytes = transfer.group(2);
        boolean takenBack = bytes.equals("0") || bytes.equals(openBytes.get(object));
        if (takenBack) {
            boolean sentWhole = transfer.group(3).equals(openBytes.remove(object));
            if (sentWhole && unconfirmedSince == null) {
                unconfirmedSince = now;
            }
            movingSince.remove(object);
            return false;
        }
        openBytes.put(object, bytes);
        boolean doubtful = unconfirmedSince != null && now - unconfirmedSince > limitNanos;
        long moving = now - movingSince.computeIfAbsent(object, _ -> now);
        boolean advanced = moving > (doubtful ? limitNanos : bufferNanos);
        if (openBytes.size() > mostOpen) {
            mostOpen = openBytes.size();
            unconfirmedSince = null;
            advanced = true;
        }
        return advanced;
    }

    // Git LFS shows an object that it sent up to minutes late. Only objects that the other side already had are news.
    private boolean counted(Matcher lfs) {
        int alreadyThere = Integer.parseInt(lfs.group(1)) - mostOpen;
        int total = Integer.parseInt(lfs.group(2));
        boolean advanced = alreadyThere > mostAlreadyThere || total != shownTotal;
        mostAlreadyThere = Math.max(mostAlreadyThere, alreadyThere);
        shownTotal = total;
        return advanced;
    }
}
