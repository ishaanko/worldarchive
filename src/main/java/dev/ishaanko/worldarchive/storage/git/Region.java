package dev.ishaanko.worldarchive.storage.git;

import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The chunks of one region file ({@code r.<x>.<z>.mca}) without the file's unused space. Git stores them as up to 16
 * buckets of 8 by 8 chunks, whose bytes are a persisted format: {@code WARB}, version, bucket number, then for each chunk
 * its index (2 bytes), timestamp (4), length (4) and payload.
 */
record Region(List<Chunk> chunks) {
    static final int CHUNKS = 1_024;
    static final int BUCKETS = 16;
    static final int SECTOR_BYTES = 4_096;
    static final int TABLES_BYTES = 2 * SECTOR_BYTES;
    static final int MAXIMUM_PAYLOAD_BYTES = 255 * SECTOR_BYTES - Integer.BYTES;
    static final long MAXIMUM_FILE_BYTES = 256L << 20;
    private static final int MAGIC = 'W' << 24 | 'A' << 16 | 'R' << 8 | 'B';
    private static final int VERSION = 1;
    private static final int BUCKET_HEADER_BYTES = Integer.BYTES + 2;
    private static final int CHUNK_HEADER_BYTES = Short.BYTES + 2 * Integer.BYTES;
    private static final int MEMORY_MEGABYTES = 512;
    private static final Semaphore MEMORY = new Semaphore(MEMORY_MEGABYTES, true);
    static final long MAXIMUM_BUCKET_BYTES =
            BUCKET_HEADER_BYTES + (long) CHUNKS / BUCKETS * (CHUNK_HEADER_BYTES + MAXIMUM_PAYLOAD_BYTES);
    private static final Pattern FILE_NAME = Pattern.compile("(?:.*/)?r\\.(-?[0-9]{1,11})\\.(-?[0-9]{1,11})\\.mca");

    /** A chunk without a payload is one the game cleared, kept for its timestamp. */
    record Chunk(int index, int timestamp, ByteBuffer payload) {
        int bucket() {
            return index / 32 / 8 * 4 + index % 32 / 8;
        }

        boolean present() {
            return payload.hasRemaining();
        }

        int sectors() {
            return present() ? Math.ceilDiv(Integer.BYTES + payload.remaining(), SECTOR_BYTES) : 0;
        }
    }

    interface Reservation extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Waits until all workers together hold few enough regions in memory; one that needs more than the limit runs alone.
     * A thread that holds a reservation must not ask for another.
     */
    static Reservation reserve(long bytes) throws InterruptedException {
        int megabytes = Math.clamp(Math.ceilDiv(bytes, 1L << 20), 1, MEMORY_MEGABYTES);
        MEMORY.acquire(megabytes);
        return () -> MEMORY.release(megabytes);
    }

    static boolean isRegionFile(String path) {
        Matcher name = FILE_NAME.matcher(path);
        return name.matches() && isCanonicalInt(name.group(1)) && isCanonicalInt(name.group(2));
    }

    private static boolean isCanonicalInt(String text) {
        try {
            return Integer.toString(Integer.parseInt(text)).equals(text);
        } catch (NumberFormatException exception) {
            return false;
        }
    }

    /** Empty unless the file follows every rule of the format, so an odd file is stored whole instead. */
    static Optional<Region> parse(ByteBuffer file) {
        int size = file.remaining();
        if (size < TABLES_BYTES || size % SECTOR_BYTES != 0) {
            return Optional.empty();
        }
        List<Chunk> chunks = new ArrayList<>();
        long[] extents = new long[CHUNKS];
        for (int index = 0; index < CHUNKS; index++) {
            int location = file.getInt(index * Integer.BYTES);
            int timestamp = file.getInt(SECTOR_BYTES + index * Integer.BYTES);
            if (location == 0) {
                if (timestamp != 0) {
                    chunks.add(new Chunk(index, timestamp, ByteBuffer.allocate(0)));
                }
                continue;
            }
            long start = (long) (location >>> 8) * SECTOR_BYTES;
            long allocated = (long) (location & 0xFF) * SECTOR_BYTES;
            if (start < TABLES_BYTES || allocated == 0 || start + allocated > size) {
                return Optional.empty();
            }
            int length = file.getInt((int) start);
            if (length < 1 || length > allocated - Integer.BYTES) {
                return Optional.empty();
            }
            extents[index] = start << 32 | start + allocated;
            chunks.add(new Chunk(index, timestamp, file.slice((int) start + Integer.BYTES, length)));
        }
        return overlap(extents) ? Optional.empty() : Optional.of(new Region(chunks));
    }

    /** @param extents the start of each chunk in the high half and its end in the low half */
    private static boolean overlap(long[] extents) {
        Arrays.sort(extents);
        for (int index = 1; index < extents.length; index++) {
            if (extents[index] != 0 && extents[index] >>> 32 < (int) extents[index - 1]) {
                return true;
            }
        }
        return false;
    }

    List<Integer> bucketNumbers() {
        return chunks.stream().map(Chunk::bucket).distinct().sorted().toList();
    }

    List<Chunk> chunksOf(int bucket) {
        return chunks.stream().filter(chunk -> chunk.bucket() == bucket).toList();
    }

    ByteBuffer encode(int bucket, Arena arena) {
        List<Chunk> members = chunksOf(bucket);
        long size = BUCKET_HEADER_BYTES;
        for (Chunk chunk : members) {
            size += CHUNK_HEADER_BYTES + chunk.payload().remaining();
        }
        ByteBuffer bytes = arena.allocate(size).asByteBuffer();
        bytes.putInt(MAGIC).put((byte) VERSION).put((byte) bucket);
        for (Chunk chunk : members) {
            bytes.putShort((short) chunk.index()).putInt(chunk.timestamp()).putInt(chunk.payload().remaining());
            bytes.put(chunk.payload().duplicate());
        }
        return bytes.flip();
    }

    static List<Chunk> decode(int bucket, ByteBuffer encoded) throws GitStorageException {
        ByteBuffer bytes = encoded.duplicate();
        if (bytes.remaining() < BUCKET_HEADER_BYTES || bytes.getInt() != MAGIC) {
            throw damaged(bucket, "does not start with the bucket marker");
        }
        if (bytes.get() != VERSION) {
            throw damaged(bucket, "has a format version this WorldArchive does not know");
        }
        if (bytes.get() != bucket || !bytes.hasRemaining()) {
            throw damaged(bucket, "names a different bucket number or holds no chunk");
        }
        List<Chunk> chunks = new ArrayList<>();
        int previous = -1;
        while (bytes.hasRemaining()) {
            if (bytes.remaining() < CHUNK_HEADER_BYTES) {
                throw damaged(bucket, "ends inside a chunk");
            }
            int index = Short.toUnsignedInt(bytes.getShort());
            int timestamp = bytes.getInt();
            int length = bytes.getInt();
            if (length < 0 || length > MAXIMUM_PAYLOAD_BYTES || length > bytes.remaining()) {
                throw damaged(bucket, "holds a chunk with an impossible length");
            }
            Chunk chunk = new Chunk(index, timestamp, bytes.slice(bytes.position(), length));
            if (index <= previous || chunk.bucket() != bucket || length == 0 && timestamp == 0) {
                throw damaged(bucket, "holds a chunk that does not belong there");
            }
            chunks.add(chunk);
            previous = index;
            bytes.position(bytes.position() + length);
        }
        return chunks;
    }

    static Region ofBuckets(List<Chunk> chunks) {
        return new Region(chunks.stream().sorted(Comparator.comparingInt(Chunk::index)).toList());
    }

    /** The file a restore writes: chunks in index order from sector 2, with no free sectors and zeros after each. */
    ByteBuffer compacted(Arena arena) {
        int sectors = TABLES_BYTES / SECTOR_BYTES + chunks.stream().mapToInt(Chunk::sectors).sum();
        ByteBuffer file = arena.allocate((long) sectors * SECTOR_BYTES).asByteBuffer();
        int sector = TABLES_BYTES / SECTOR_BYTES;
        for (Chunk chunk : chunks) {
            file.putInt(SECTOR_BYTES + chunk.index() * Integer.BYTES, chunk.timestamp());
            if (chunk.present()) {
                int length = chunk.payload().remaining();
                file.putInt(chunk.index() * Integer.BYTES, sector << 8 | chunk.sectors());
                file.putInt(sector * SECTOR_BYTES, length);
                file.put(sector * SECTOR_BYTES + Integer.BYTES, chunk.payload(), 0, length);
                sector += chunk.sectors();
            }
        }
        return file;
    }

    private static GitStorageException damaged(int bucket, String problem) {
        return new GitStorageException(
                "Region bucket " + bucket + " of the snapshot " + problem + "; the snapshot is damaged");
    }
}
