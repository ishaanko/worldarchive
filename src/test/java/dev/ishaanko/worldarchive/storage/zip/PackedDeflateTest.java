package dev.ishaanko.worldarchive.storage.zip;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.Inflater;
import org.junit.jupiter.api.Test;

class PackedDeflateTest {
    @Test
    void zlibReadsBackEveryLengthOfZeroRunAtEveryPlace() throws Exception {
        for (int length = 0; length <= 9_000; length += length < 4_200 ? 1 : 97) {
            byte[] raw = ZipTestFixtures.bytes(3 * length + 20_000, length);
            Arrays.fill(raw, 0, length, (byte) 0);
            Arrays.fill(raw, length + 10_000, 2 * length + 10_000, (byte) 0);
            Arrays.fill(raw, raw.length - length, raw.length, (byte) 0);
            assertReadsBack(raw);
        }
    }

    @Test
    void zlibReadsBackDataAroundTheLongestStoredBlock() throws Exception {
        for (int length : new int[] {0, 65_534, 65_535, 65_536, 131_070, 131_071, ParallelZipOutput.CHUNK_BYTES}) {
            assertReadsBack(ZipTestFixtures.bytes(length, length));
        }
    }

    @Test
    void leavesChunksThatAreNotCompressedToZlib() {
        ByteBuffer numbers = ByteBuffer.allocate(80_000);
        for (long number = 0; numbers.hasRemaining(); number++) {
            numbers.putLong(number);
        }

        assertNull(PackedDeflate.deflate(numbers.array(), false, true));
        assertNull(PackedDeflate.deflate("minecraft:stone".repeat(1_000).getBytes(), false, true));
    }

    private static void assertReadsBack(byte[] raw) throws Exception {
        for (boolean last : new boolean[] {false, true}) {
            byte[] packed = PackedDeflate.deflate(raw, last, last);
            try (Inflater inflater = new Inflater(true)) {
                inflater.setInput(packed);
                byte[] read = new byte[raw.length + 1];
                int length = 0;
                for (int count = 1; count > 0; length += count) {
                    count = inflater.inflate(read, length, read.length - length);
                }
                assertArrayEquals(raw, Arrays.copyOf(read, length));
                assertEquals(last, inflater.finished());
                assertEquals(0, inflater.getRemaining());
            }
        }
    }
}
