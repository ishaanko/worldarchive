package dev.ishaanko.worldarchive.support;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.UUID;

/** Bounded reads and atomic writes of small UTF-8 metadata files. */
public final class AtomicFiles {
    private static final int MAXIMUM_METADATA_BYTES = 64 * 1_024 * 1_024;
    // Windows refuses a replace while an antivirus or sync client holds the target open.
    private static final int REPLACE_ATTEMPTS = 5;
    private static final long REPLACE_RETRY_MILLIS = 50;

    private AtomicFiles() {
    }

    public static String readUtf8(Path source) throws IOException {
        return readUtf8(source, MAXIMUM_METADATA_BYTES);
    }

    public static String readUtf8(Path source, int maximumBytes) throws IOException {
        Path file = source.toAbsolutePath().normalize();
        var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!FileSystemSafety.isOrdinaryRegularFile(attributes)) {
            throw new IOException("Metadata source is not a safe regular file: " + file);
        }
        String tooLarge = "Metadata file exceeds the safety limit: " + file;
        if (attributes.size() > maximumBytes) {
            throw new IOException(tooLarge);
        }
        try (InputStream input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] encoded = input.readNBytes(maximumBytes + 1);
            if (encoded.length > maximumBytes) {
                throw new IOException(tooLarge);
            }
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(encoded)).toString();
        } catch (CharacterCodingException exception) {
            throw new IOException("Metadata file is not valid UTF-8: " + file, exception);
        }
    }

    public static void writeUtf8(Path target, String content) throws IOException {
        writeUtf8(target, content, MAXIMUM_METADATA_BYTES);
    }

    /** A failed write or replace leaves the previous file as it was. */
    public static void writeUtf8(Path target, String content, int maximumBytes) throws IOException {
        Path file = target.toAbsolutePath().normalize();
        byte[] encoded = content.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > maximumBytes) {
            throw new IOException("Metadata content exceeds the safety limit: " + file);
        }
        Path parent = file.getParent();
        Files.createDirectories(parent);
        Path temporary = parent.resolve("." + file.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(
                    temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            replace(temporary, file);
        } catch (IOException | RuntimeException exception) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException | RuntimeException cleanupFailure) {
                exception.addSuppressed(cleanupFailure);
            }
            throw exception;
        }
        flushDirectory(parent);
    }

    // Windows reports a target held open as access denied or a plain file system error; anything else is final.
    private static void replace(Path temporary, Path target) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (FileSystemException exception) {
                boolean locked = exception instanceof AccessDeniedException
                        || exception.getClass() == FileSystemException.class;
                if (!locked || attempt == REPLACE_ATTEMPTS) {
                    throw exception;
                }
                try {
                    Thread.sleep(REPLACE_RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw exception;
                }
            }
        }
    }

    /** Best effort: Windows cannot open a directory as a channel, and the rename already succeeded. */
    public static void flushDirectory(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Nothing to do where the platform cannot sync a directory.
        }
    }
}
