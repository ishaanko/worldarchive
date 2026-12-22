package dev.ishaanko.worldarchive.storage.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class RegionTest {
    private static final int SECTOR = Region.SECTOR_BYTES;
    private static final byte[] EXTERNAL_CHUNK_MARKER = {(byte) 130};

    @Test
    void bucketsGiveBackEveryChunkInACompactedFile() throws Exception {
        Region region = parse(scattered(40, 0).timestamp(600, 1_234));
        assertEquals(List.of(0, 1, 5, 11, 15), region.bucketNumbers());

        List<Region.Chunk> chunks = new ArrayList<>();
        for (int bucket : region.bucketNumbers()) {
            chunks.addAll(Region.decode(bucket, region.encode(bucket, Arena.ofAuto())));
        }
        Region rebuilt = Region.ofBuckets(chunks);

        assertEquals(region, rebuilt);
        ByteBuffer file = rebuilt.compacted(Arena.ofAuto());
        assertEquals(region, Region.parse(file).orElseThrow());
        assertCompacted(file);
    }

    @Test
    void theSameChunksAtOtherSectorsGiveTheSameBytes() {
        Region first = parse(scattered(40, 0));
        Region second = parse(scattered(60, 15));

        for (int bucket : first.bucketNumbers()) {
            assertEquals(first.encode(bucket, Arena.ofAuto()), second.encode(bucket, Arena.ofAuto()));
        }
        assertEquals(first.compacted(Arena.ofAuto()), second.compacted(Arena.ofAuto()));
    }

    @Test
    void changingOneChunkChangesOnlyItsBucket() {
        Region before = parse(scattered(40, 0));
        Region after = parse(scattered(40, 0).chunk(300, 25, 4, RegionFileBuilder.payload(9_000, 99)));

        List<Integer> changed = before.bucketNumbers().stream()
                .filter(bucket -> !before.encode(bucket, Arena.ofAuto()).equals(after.encode(bucket, Arena.ofAuto())))
                .toList();

        assertEquals(List.of(5), changed);
    }

    @Test
    void bucketBytesAreAPersistedFormat() {
        Region region = parse(new RegionFileBuilder(3).chunk(268, 2, 1, new byte[] {2, 9, 9}).timestamp(268, 4)
                .timestamp(301, 8));

        assertEquals(ByteBuffer.wrap(HexFormat.of().parseHex(
                "57415242" + "01" + "05" + "010c0000000400000003020909" + "012d0000000800000000")),
                region.encode(5, Arena.ofAuto()));
    }

    @Test
    void anEmptyRegionKeepsItsTimestamps() {
        assertEquals(List.of(), parse(new RegionFileBuilder(2)).bucketNumbers());
        byte[] file = new RegionFileBuilder(2).timestamp(12, 99).timestamp(1_000, -5).bytes();
        Region region = Region.parse(ByteBuffer.wrap(file)).orElseThrow();
        assertEquals(List.of(1, 13), region.bucketNumbers());
        assertEquals(ByteBuffer.wrap(file), region.compacted(Arena.ofAuto()));
    }

    static Stream<byte[]> filesThatBreakARule() {
        byte[] valid = valid().bytes();
        return Stream.of(
                new byte[SECTOR],
                Arrays.copyOf(valid, valid.length + 1),
                valid().location(5, 1 << 8 | 1).bytes(),
                valid().location(5, 8 << 8).bytes(),
                valid().location(5, 7 << 8 | 2).lengthField(7, 10).bytes(),
                valid().location(5, 0xFFFFFF << 8 | 1).bytes(),
                valid().location(5, 6 << 8 | 1).lengthField(6, 10).bytes(),
                valid().location(5, 2 << 8 | 1).bytes(),
                valid().lengthField(2, 0).bytes(),
                valid().lengthField(2, -1).bytes(),
                valid().lengthField(2, SECTOR - 3).bytes());
    }

    @ParameterizedTest
    @MethodSource("filesThatBreakARule")
    void aFileThatBreaksARuleIsNotParsed(byte[] file) {
        assertFalse(Region.parse(ByteBuffer.wrap(file)).isPresent());
    }

    @Test
    void aChunkMayFillItsSectors() {
        assertTrue(Region.parse(ByteBuffer.wrap(valid().lengthField(2, SECTOR - 4).bytes())).isPresent());
    }

    static Stream<byte[]> damagedBuckets() {
        byte[] good = chunk(268, 4, 3, 2, 9, 9);
        byte[] valid = bucket(5, good);
        return Stream.of(
                Arrays.copyOf(valid, 4),
                replaced(valid, 0, 'X'),
                replaced(valid, 4, 2),
                replaced(valid, 5, 6),
                bucket(5),
                bucket(5, chunk(301, 4, 1, 1), good),
                bucket(5, good, good),
                bucket(5, chunk(0, 4, 1, 1)),
                bucket(5, chunk(4_000, 4, 1, 1)),
                Arrays.copyOf(valid, valid.length - 1),
                Arrays.copyOf(valid, 6 + 5),
                Arrays.copyOf(valid, valid.length + 2),
                bucket(5, chunk(268, 0, 0)),
                bucket(5, chunk(268, 4, Region.MAXIMUM_PAYLOAD_BYTES + 1)),
                bucket(5, chunk(268, 4, -1)));
    }

    @ParameterizedTest
    @MethodSource("damagedBuckets")
    void aDamagedBucketIsRefused(byte[] bytes) {
        assertThrows(GitStorageException.class, () -> Region.decode(5, ByteBuffer.wrap(bytes)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"r.0.0.mca", "region/r.-1.31.mca", "DIM-1/region/r.-2147483648.2147483647.mca"})
    void recognizesRegionFiles(String path) {
        assertTrue(Region.isRegionFile(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"r.01.0.mca", "r.-0.0.mca", "r.2147483648.0.mca", "r.0.0.mcc", "R.0.0.MCA", "xr.0.0.mca"})
    void otherNamesAreNotRegionFiles(String path) {
        assertFalse(Region.isRegionFile(path));
    }

    private static Region parse(RegionFileBuilder file) {
        return Region.parse(ByteBuffer.wrap(file.bytes())).orElseThrow();
    }

    /** Chunk 0 in sector 2 and chunk 33 in sectors 5 and 6 of a file of 8. */
    private static RegionFileBuilder valid() {
        return new RegionFileBuilder(8)
                .chunk(0, 2, 1, RegionFileBuilder.payload(100, 1))
                .chunk(33, 5, 2, RegionFileBuilder.payload(5_000, 2))
                .timestamp(0, 7);
    }

    /** Chunks below, at and above whole sectors, one with a spare sector and one stored outside the file. */
    private static RegionFileBuilder scattered(int sectors, int shift) {
        return new RegionFileBuilder(sectors)
                .chunk(1_023, 4 + shift, 1, EXTERNAL_CHUNK_MARKER).timestamp(1_023, 5)
                .chunk(0, 30 + shift, 1, RegionFileBuilder.payload(100, 1)).timestamp(0, 6)
                .chunk(9, 2 + shift, 1, RegionFileBuilder.payload(SECTOR - 4, 2))
                .chunk(37, 10 + shift, 3, RegionFileBuilder.payload(3 * SECTOR - 4 - 1_000, 3)).timestamp(37, -7)
                .chunk(300, 25 + shift, 4, RegionFileBuilder.payload(9_000, 4))
                .chunk(40, 35 + shift, 2, RegionFileBuilder.payload(SECTOR + 1, 5));
    }

    /** Sectors follow chunk order from sector 2 without gaps, and every tail is zero. */
    private static void assertCompacted(ByteBuffer file) {
        int sector = 2;
        for (int index = 0; index < Region.CHUNKS; index++) {
            int location = file.getInt(index * Integer.BYTES);
            if (location == 0) {
                continue;
            }
            assertEquals(sector, location >>> 8);
            int start = sector * SECTOR;
            sector += location & 0xFF;
            for (int tail = start + 4 + file.getInt(start); tail < sector * SECTOR; tail++) {
                assertEquals(0, file.get(tail));
            }
        }
        assertEquals(sector * SECTOR, file.capacity());
    }

    private static byte[] bucket(int number, byte[]... chunks) {
        ByteBuffer bytes = ByteBuffer.allocate(6 + Stream.of(chunks).mapToInt(chunk -> chunk.length).sum());
        bytes.put(new byte[] {'W', 'A', 'R', 'B', 1, (byte) number});
        for (byte[] chunk : chunks) {
            bytes.put(chunk);
        }
        return bytes.array();
    }

    private static byte[] chunk(int index, int timestamp, int length, int... payload) {
        ByteBuffer bytes = ByteBuffer.allocate(10 + payload.length);
        bytes.putShort((short) index).putInt(timestamp).putInt(length);
        for (int value : payload) {
            bytes.put((byte) value);
        }
        return bytes.array();
    }

    private static byte[] replaced(byte[] bytes, int offset, int value) {
        byte[] copy = bytes.clone();
        copy[offset] = (byte) value;
        return copy;
    }
}
