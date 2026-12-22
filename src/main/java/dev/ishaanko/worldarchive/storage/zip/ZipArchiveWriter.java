package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.LongConsumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

/** Writes a capture without checking it: the store reads the archive back before it publishes it. */
final class ZipArchiveWriter {
    private static final byte[] NO_DATA = {};

    private ZipArchiveWriter() {
    }

    static void write(BackupCapture capture, Path target, LongConsumer progress) throws IOException {
        long time = capture.manifest().createdAt().toEpochMilli();
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                ParallelZipOutput zip = new ParallelZipOutput(
                        new BufferedOutputStream(Channels.newOutputStream(channel), 1 << 16), progress)) {
            zip.add(entry(ZipArchiveFormat.MANIFEST_ENTRY, time), bytes(ZipArchiveFormat.encodeManifest(capture.manifest())));
            zip.add(entry(ZipArchiveFormat.WORLD_PREFIX, time), bytes(NO_DATA));
            for (var worldEntry : worldEntries(capture).entrySet()) {
                boolean folder = worldEntry.getValue().endsWith("/");
                try (InputStream data = folder ? bytes(NO_DATA) : Files.newInputStream(
                        PortablePath.resolveInside(capture.worldDirectory(), worldEntry.getKey()), LinkOption.NOFOLLOW_LINKS)) {
                    zip.add(entry(worldEntry.getValue(), time), data);
                }
            }
            zip.add(entry(ZipArchiveFormat.INVENTORY_ENTRY, time), bytes(ZipArchiveFormat.encodeInventory(capture.inventory())));
            zip.finish();
            channel.force(true);
        }
    }

    /** Entry names by world path, empty folders included, in the order every version has written them. */
    private static SortedMap<String, String> worldEntries(BackupCapture capture) throws IOException {
        SortedMap<String, String> entries = new TreeMap<>();
        Path root = capture.worldDirectory();
        try (Stream<Path> tree = Files.walk(root)) {
            for (Path folder : tree.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)).skip(1).toList()) {
                String path = portable(root.relativize(folder));
                entries.put(path, ZipArchiveFormat.WORLD_PREFIX + path + "/");
            }
        }
        capture.inventory().files().forEach(file -> entries.put(file.path(), ZipArchiveFormat.WORLD_PREFIX + file.path()));
        return entries;
    }

    private static InputStream bytes(byte[] data) {
        return new ByteArrayInputStream(data);
    }

    private static ZipEntry entry(String name, long time) {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(time);
        return entry;
    }

    private static String portable(Path relative) throws ZipBackupException {
        try {
            return PortablePath.fromRelativePath(relative);
        } catch (IllegalArgumentException exception) {
            throw new ZipBackupException(exception.getMessage() + ", so a ZIP backup cannot store it.", exception);
        }
    }
}
