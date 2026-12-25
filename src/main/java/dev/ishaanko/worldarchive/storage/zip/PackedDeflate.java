package dev.ishaanko.worldarchive.storage.zip;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Deflates region files, which hold compressed chunks with zeros between them: only the zeros and the file's header
 * shrink, and the rest is stored. zlib needs several times the processor time to save less than one percent more.
 */
final class PackedDeflate extends ByteArrayOutputStream {
    /** Where each chunk is and when it was saved. */
    private static final int HEADER_BYTES = 8_192;
    private static final int SHORTEST_RUN = 32;
    private static final int LONGEST_RUN = 4_096;
    private static final int LONGEST_STORED = 65_535;
    /** Odd, so that the samples of a list of numbers do not all come from the same byte of each number. */
    private static final int SAMPLE_STEP = 7;
    /** In compressed data two bytes are equal 1 time in 256. Up to 10% more than that still counts as compressed. */
    private static final double MOST_REPEATS = 1.1 / 256;
    /** Closes an empty stored block. zlib ends all output it flushes with one. */
    private static final byte[] NO_LENGTH = {0, 0, (byte) 0xff, (byte) 0xff};
    /** What zlib makes of a run of zeros, by its length, up to the length of the stored block at its end. */
    private static final AtomicReferenceArray<byte[]> RUNS = new AtomicReferenceArray<>(LONGEST_RUN + 1);

    private final int[] samples = new int[256];
    /** A stored block is started and its length comes next. */
    private boolean blockStarted;

    private PackedDeflate(int size) {
        super(size);
    }

    /** Whole deflate blocks that end on a byte boundary, or null for data that is not compressed and needs zlib. */
    static byte[] deflate(byte[] raw, boolean first, boolean last) {
        PackedDeflate output = new PackedDeflate(raw.length + 1_024);
        int stored = first ? Math.min(HEADER_BYTES, raw.length) : 0;
        if (first) {
            output.writeBytes(ParallelZipOutput.zlib(raw, 0, stored, false));
        }
        for (int index = stored; index < raw.length; index++) {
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
        output.finishBlock();
        if (last) {
            output.write(1);
            output.writeBytes(NO_LENGTH);
        }
        return output.looksCompressed() ? output.toByteArray() : null;
    }

    private void store(byte[] raw, int start, int end) {
        for (int index = start; index < end; index += SAMPLE_STEP) {
            samples[raw[index] & 0xff]++;
        }
        for (int index = start; index < end; index += LONGEST_STORED) {
            int length = Math.min(LONGEST_STORED, end - index);
            if (!blockStarted) {
                write(0);
            }
            write(length);
            write(length >> 8);
            write(~length);
            write(~length >> 8);
            write(raw, index, length);
            blockStarted = false;
        }
    }

    private void zeros(int length) {
        for (int left = length; left > 0; left -= LONGEST_RUN) {
            finishBlock();
            writeBytes(run(Math.min(LONGEST_RUN, left)));
            blockStarted = true;
        }
    }

    private void finishBlock() {
        if (blockStarted) {
            writeBytes(NO_LENGTH);
            blockStarted = false;
        }
    }

    private static byte[] run(int length) {
        byte[] known = RUNS.get(length);
        if (known != null) {
            return known;
        }
        byte[] flushed = ParallelZipOutput.zlib(new byte[length], 0, length, false);
        byte[] run = Arrays.copyOf(flushed, flushed.length - NO_LENGTH.length);
        RUNS.set(length, run);
        return run;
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
