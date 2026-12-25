package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.support.ParallelWork;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.LongConsumer;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Deflates on several workers: each chunk ends on a byte boundary, so an entry's chunks join into one deflate stream. */
final class ParallelZipOutput implements AutoCloseable {
    static final int CHUNK_BYTES = 256 * 1_024;
    private static final int PENDING_CHUNKS = 2 * ParallelWork.CPU_WORKERS;

    private final ExecutorService workers =
            Executors.newFixedThreadPool(ParallelWork.CPU_WORKERS, Thread.ofVirtual().factory());
    private final Queue<Future<Chunk>> pending = new ArrayDeque<>();
    private final Container container;
    private final LongConsumer progress;
    private long written;

    ParallelZipOutput(OutputStream output, LongConsumer progress) {
        this.container = new Container(output);
        this.progress = progress;
    }

    void add(ZipEntry entry, InputStream data) throws IOException {
        boolean region = entry.getName().endsWith(".mca");
        ZipEntry started = entry;
        boolean last;
        do {
            byte[] raw = data.readNBytes(CHUNK_BYTES);
            last = raw.length < CHUNK_BYTES;
            submit(started, raw, region, last);
            started = null;
        } while (!last);
    }

    private void submit(ZipEntry started, byte[] raw, boolean region, boolean last) throws IOException {
        pending.add(workers.submit(() -> Chunk.deflate(started, raw, region, last)));
        if (pending.size() == PENDING_CHUNKS) {
            writeNext();
        }
    }

    void finish() throws IOException {
        while (!pending.isEmpty()) {
            writeNext();
        }
        container.finish();
        container.flush();
    }

    private void writeNext() throws IOException {
        try {
            Chunk chunk = pending.remove().get();
            container.append(chunk);
            written += chunk.raw().length;
            progress.accept(written);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Writing the ZIP backup was interrupted");
        } catch (ExecutionException exception) {
            throw new IOException("The world could not be compressed", exception.getCause());
        }
    }

    @Override
    public void close() throws IOException {
        workers.shutdownNow();
        workers.close();
        container.close();
    }

    /** Whole deflate blocks that end on a byte boundary. */
    static byte[] zlib(byte[] raw, int start, int size, boolean last) {
        byte[] output = new byte[size + 1_024];
        int length = 0;
        try (Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true)) {
            deflater.setInput(raw, start, size);
            if (last) {
                deflater.finish();
            }
            int flush = last ? Deflater.NO_FLUSH : Deflater.SYNC_FLUSH;
            int count;
            while ((count = deflater.deflate(output, length, output.length - length, flush)) > 0) {
                length += count;
                if (length == output.length) {
                    output = Arrays.copyOf(output, 2 * length);
                }
            }
        }
        return Arrays.copyOf(output, length);
    }

    /** @param entry the entry this chunk starts, or null when it continues the last one */
    private record Chunk(ZipEntry entry, byte[] raw, ByteBuffer deflated) {
        static Chunk deflate(ZipEntry entry, byte[] raw, boolean region, boolean last) {
            byte[] packed = region ? PackedDeflate.deflate(raw, entry != null, last) : null;
            return new Chunk(entry, raw, ByteBuffer.wrap(packed == null ? zlib(raw, 0, raw.length, last) : packed));
        }
    }

    /** Lets the JDK write headers, checksums and the central directory around data that is already deflated. */
    private static final class Container extends ZipOutputStream {
        private final DeflatedSource deflated = new DeflatedSource();

        Container(OutputStream output) {
            super(output, StandardCharsets.UTF_8);
            def.end();
            def = deflated;
            buf = new byte[1 << 16];
        }

        void append(Chunk chunk) throws IOException {
            if (chunk.entry() != null) {
                putNextEntry(chunk.entry());
            }
            deflated.next = chunk.deflated();
            write(chunk.raw());
        }
    }

    private static final class DeflatedSource extends Deflater {
        private ByteBuffer next = ByteBuffer.allocate(0);
        private boolean finishing;
        private long read;
        private long written;

        @Override
        public void setInput(byte[] raw, int offset, int length) {
            read += length;
        }

        @Override
        public boolean needsInput() {
            return !next.hasRemaining();
        }

        @Override
        public int deflate(byte[] output, int offset, int length) {
            int count = Math.min(length, next.remaining());
            next.get(output, offset, count);
            written += count;
            return count;
        }

        @Override
        public void finish() {
            finishing = true;
        }

        @Override
        public boolean finished() {
            return finishing && !next.hasRemaining();
        }

        @Override
        public long getBytesRead() {
            return read;
        }

        @Override
        public long getBytesWritten() {
            return written;
        }

        @Override
        public void reset() {
            finishing = false;
            read = 0;
            written = 0;
        }
    }
}
