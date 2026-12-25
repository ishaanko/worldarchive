package dev.ishaanko.worldarchive.storage.zip;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.zip.Deflater;

/**
 * Deflates region files, which hold compressed chunks with zeros between them: only the zeros shrink, and the rest is
 * stored. zlib needs several times the processor time to save less than one percent more.
 */
final class PackedDeflate extends ByteArrayOutputStream {
    private static final int SHORTEST_RUN = 32;
    private static final int LONGEST_RUN = 4_096;
    private static final int LONGEST_STORED = 65_535;
    /** Odd, so that the samples of a list of numbers do not all come from the same byte of each number. */
    private static final int SAMPLE_STEP = 7;
    /** In compressed data two bytes are equal 1 time in 256. Up to 10% more than that still counts as compressed. */
    private static final double MOST_REPEATS = 1.1 / 256;
    /** What zlib makes of a run of zeros, by its length. */
    private static final AtomicReferenceArray<byte[]> RUNS = new AtomicReferenceArray<>(LONGEST_RUN + 1);

    private final int[] samples = new int[256];

    private PackedDeflate(int size) {
        super(size);
    }

    /** Whole deflate blocks that end on a byte boundary, or null for data that is not compressed and needs zlib. */
    static byte[] deflate(byte[] raw, boolean last) {
        PackedDeflate output = new PackedDeflate(raw.length + 1_024);
        int stored = 0;
        for (int index = 0; index < raw.length; index++) {
            int run = index;
            while (index < raw.length && raw[index] == 0) {
                index++;
            }
            if (index - run >= SHORTEST_RUN) {
                output.store(raw, stored, run);
                output.zeros(index - run);
                stored = index;
            }
        }
        output.store(raw, stored, raw.length);
        if (last) {
            output.storedBlock(1, raw, raw.length, 0);
        }
        return output.looksCompressed() ? output.toByteArray() : null;
    }

    private void store(byte[] raw, int start, int end) {
        for (int index = start; index < end; index += SAMPLE_STEP) {
            samples[raw[index] & 0xff]++;
        }
        for (int index = start; index < end; index += LONGEST_STORED) {
            storedBlock(0, raw, index, Math.min(LONGEST_STORED, end - index));
        }
    }

    /** RFC 1951, section 3.2.4. The block starts on a byte boundary, so its three header bits fill a byte. */
    private void storedBlock(int lastBlock, byte[] raw, int start, int length) {
        write(lastBlock);
        write(length);
        write(length >> 8);
        write(~length);
        write(~length >> 8);
        write(raw, start, length);
    }

    private void zeros(int length) {
        for (int left = length; left > 0; left -= LONGEST_RUN) {
            writeBytes(run(Math.min(LONGEST_RUN, left)));
        }
    }

    private static byte[] run(int length) {
        byte[] known = RUNS.get(length);
        if (known != null) {
            return known;
        }
        try (Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true)) {
            deflater.setInput(new byte[length]);
            byte[] output = new byte[LONGEST_RUN];
            int count = deflater.deflate(output, 0, output.length, Deflater.SYNC_FLUSH);
            byte[] run = Arrays.copyOf(output, count);
            RUNS.set(length, run);
            return run;
        }
    }

    private boolean looksCompressed() {
        double count = 0;
        double repeats = 0;
        for (int sample : samples) {
            count += sample;
            repeats += (double) sample * (sample - 1);
        }
        return repeats <= MOST_REPEATS * count * count;
    }
}
