package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.support.Digests;
import dev.ishaanko.worldarchive.support.PathCollisions;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** The files of one captured world, sorted by path. Stored manifests hold both digests, so their framing never changes. */
public record WorldInventory(List<Entry> files) {
    public static final int MAXIMUM_FILES = 500_000;
    public static final long MAXIMUM_BYTES = 8L * 1_024 * 1_024 * 1_024 * 1_024;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public WorldInventory {
        files = List.copyOf(files);
        if (files.size() > MAXIMUM_FILES) {
            throw new IllegalArgumentException("World contains more than " + MAXIMUM_FILES + " files");
        }
        PathCollisions collisions = new PathCollisions();
        String previous = null;
        long bytes = 0;
        for (Entry file : files) {
            if (previous != null && previous.compareTo(file.path) >= 0) {
                throw new IllegalArgumentException("World inventory paths must be strictly sorted");
            }
            previous = file.path;
            collisions.add(file.path, true);
            bytes += file.size();
            if (bytes > MAXIMUM_BYTES) {
                throw new IllegalArgumentException("World is too large to capture");
            }
        }
    }

    public static WorldInventory create(List<Entry> entries) {
        return new WorldInventory(entries.stream().sorted().toList());
    }

    public long fileCount() {
        return files.size();
    }

    public long byteCount() {
        return files.stream().mapToLong(Entry::size).sum();
    }

    public String contentSha256() {
        MessageDigest digest = Digests.sha256();
        ByteBuffer number = ByteBuffer.allocate(Long.BYTES);
        for (Entry entry : files) {
            putLong(digest, number, entry.size);
            digest.update(HexFormat.of().parseHex(entry.sha256));
        }
        return Digests.hex(digest.digest());
    }

    public String inventorySha256() {
        MessageDigest digest = Digests.sha256();
        ByteBuffer number = ByteBuffer.allocate(Long.BYTES);
        for (Entry entry : files) {
            byte[] path = entry.path.getBytes(StandardCharsets.UTF_8);
            putLong(digest, number, path.length);
            digest.update(path);
            putLong(digest, number, entry.size);
            digest.update(HexFormat.of().parseHex(entry.sha256));
        }
        return Digests.hex(digest.digest());
    }

    /** Counts additions, modifications, and deletions since the supplied inventory. */
    public long changedFilesSince(WorldInventory previous) {
        Map<String, Entry> earlier = new HashMap<>();
        for (Entry entry : previous.files) {
            earlier.put(entry.path, entry);
        }
        long changed = 0;
        for (Entry entry : files) {
            if (!entry.equals(earlier.remove(entry.path))) {
                changed++;
            }
        }
        return changed + earlier.size();
    }

    private static void putLong(MessageDigest digest, ByteBuffer number, long value) {
        number.clear();
        number.putLong(value);
        digest.update(number.array());
    }

    public record Entry(String path, long size, String sha256) implements Comparable<Entry> {
        public Entry {
            path = PortablePath.validate(path);
            if (size < 0 || size > MAXIMUM_BYTES) {
                throw new IllegalArgumentException("Size of \"" + path + "\" is out of range");
            }
            if (!SHA256.matcher(sha256).matches()) {
                throw new IllegalArgumentException("SHA-256 of \"" + path + "\" is not 64 lowercase hex digits");
            }
        }

        @Override
        public int compareTo(Entry other) {
            return path.compareTo(other.path);
        }
    }
}
