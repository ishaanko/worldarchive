package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.core.WorldInventory;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.support.Digests;
import dev.ishaanko.worldarchive.support.ParallelWork;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongConsumer;
import java.util.function.UnaryOperator;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/** Reads archives that may be damaged or hostile: nothing counts until every file matches the inventory and manifest. */
final class ZipArchiveReader {
    private static final int BUFFER_BYTES = 1 << 16;

    private ZipArchiveReader() {
    }

    /** @param complete whether the archive has the central directory that other ZIP programs need */
    record Contents(BackupManifest manifest, String archiveSha256, boolean complete) {
    }

    /** Where the world goes; several workers may write files at once. */
    @FunctionalInterface
    interface Target {
        Target NONE = _ -> OutputStream.nullOutputStream();

        default void start(BackupManifest manifest) throws IOException {
        }

        default void folder(String path) throws IOException {
        }

        OutputStream file(String path) throws IOException;
    }

    static BackupManifest readManifest(Path archive) throws IOException {
        try (ZipInputStream zip = open(archive)) {
            return leadingManifest(nextEntry(zip), zip);
        } catch (ZipException | EOFException exception) {
            throw damaged("its data cannot be read", exception);
        }
    }

    static Contents read(Path archive, Target target, LongConsumer progress) throws IOException {
        // Hashing first reads the file in disk order, so the workers after it read from memory.
        String sha256 = Digests.sha256(archive);
        try (ZipFile zip = openComplete(archive)) {
            BackupManifest manifest = zip == null
                    ? readFront(archive, target, progress)
                    : readAll(zip, target, progress);
            return new Contents(manifest, sha256, zip != null);
        } catch (ZipException | EOFException exception) {
            throw damaged("its data cannot be read or it is cut short", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw interrupted();
        }
    }

    /** Null when the end of the archive is missing. */
    private static ZipFile openComplete(Path archive) throws IOException {
        try {
            return new ZipFile(archive.toFile(), StandardCharsets.UTF_8);
        } catch (ZipException exception) {
            return null;
        }
    }

    private static BackupManifest readAll(ZipFile zip, Target target, LongConsumer progress)
            throws IOException, InterruptedException {
        List<? extends ZipEntry> entries = zip.stream().toList();
        ZipEntry first = entries.isEmpty() ? null : entries.getFirst();
        BackupManifest manifest;
        try (InputStream data = first == null ? InputStream.nullInputStream() : open(zip, first)) {
            manifest = leadingManifest(first, data);
        }
        target.start(manifest);
        Pass pass = new Pass(manifest, target, progress);
        Map<String, ZipEntry> files = new HashMap<>();
        for (ZipEntry entry : entries.subList(1, entries.size())) {
            try (InputStream data = open(zip, entry)) {
                String file = pass.accept(entry, data);
                if (file != null) {
                    files.put(file, entry);
                }
            }
        }
        ParallelWork.<Map.Entry<String, ZipEntry>, RuntimeException>forEach(files.entrySet(), ParallelWork.CPU_WORKERS, file -> {
            try (InputStream data = open(zip, file.getValue())) {
                pass.extract(file.getKey(), data);
            }
        });
        pass.finish();
        return manifest;
    }

    /** Unlike {@link ZipFile}, refuses an entry whose CRC is wrong, as every other ZIP program does. */
    private static InputStream open(ZipFile zip, ZipEntry entry) throws IOException {
        return new CheckedInputStream(zip.getInputStream(entry), new CRC32()) {
            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                int read = super.read(buffer, offset, length);
                if (read < 0 && getChecksum().getValue() != entry.getCrc()) {
                    throw new ZipException("Wrong CRC of " + entry.getName());
                }
                return read;
            }
        };
    }

    /** Saves the world of an archive that lost its end: its entries can still be read from the front. */
    private static BackupManifest readFront(Path archive, Target target, LongConsumer progress) throws IOException {
        try (ZipInputStream zip = open(archive)) {
            BackupManifest manifest = leadingManifest(nextEntry(zip), zip);
            target.start(manifest);
            Pass pass = new Pass(manifest, target, progress);
            for (ZipEntry entry = nextEntry(zip); entry != null; entry = nextEntry(zip)) {
                String file = pass.accept(entry, zip);
                if (file != null) {
                    pass.extract(file, zip);
                }
            }
            pass.finish();
            return manifest;
        }
    }

    private static ZipInputStream open(Path archive) throws IOException {
        return new ZipInputStream(new BufferedInputStream(
                Files.newInputStream(archive, LinkOption.NOFOLLOW_LINKS), BUFFER_BYTES), StandardCharsets.UTF_8);
    }

    private static ZipEntry nextEntry(ZipInputStream zip) throws IOException {
        try {
            return zip.getNextEntry();
        } catch (IllegalArgumentException badName) {
            throw damaged("it holds an entry whose name cannot be read", badName);
        }
    }

    private static BackupManifest leadingManifest(ZipEntry first, InputStream data) throws IOException {
        if (first == null || !first.getName().equals(ZipArchiveFormat.MANIFEST_ENTRY)) {
            throw new ZipArchiveDamagedException("The file is not a WorldArchive ZIP backup.");
        }
        return ZipArchiveFormat.decodeManifest(readMetadata(data, ZipArchiveFormat.MAXIMUM_MANIFEST_BYTES));
    }

    private static byte[] readMetadata(InputStream data, int maximumBytes) throws IOException {
        byte[] bytes = data.readNBytes(maximumBytes + 1);
        if (bytes.length > maximumBytes) {
            throw damaged("its metadata is too large", null);
        }
        return bytes;
    }

    private static InterruptedIOException interrupted() {
        return new InterruptedIOException("Reading the ZIP backup was interrupted");
    }

    private static ZipArchiveDamagedException damaged(String reason, Throwable cause) {
        return new ZipArchiveDamagedException("The ZIP backup is damaged: " + reason + ".", cause);
    }

    private static final class Pass {
        private final BackupManifest manifest;
        private final Target target;
        private final LongConsumer progress;
        private final Set<String> fileKeys = new HashSet<>();
        private final Set<String> folderKeys = new HashSet<>();
        private final Map<String, WorldInventory.Entry> extracted = new ConcurrentHashMap<>();
        private WorldInventory inventory;
        private long worldBytes;

        Pass(BackupManifest manifest, Target target, LongConsumer progress) {
            this.manifest = manifest;
            this.target = target;
            this.progress = progress;
        }

        /** Checks an entry's name and takes in all but world files; returns the path of a file to extract, or null. */
        String accept(ZipEntry entry, InputStream data) throws IOException {
            String name = entry.getName();
            if (name.equals(ZipArchiveFormat.INVENTORY_ENTRY)) {
                if (inventory != null) {
                    throw damaged("it holds two file lists", null);
                }
                inventory = ZipArchiveFormat.decodeInventory(readMetadata(data, ZipArchiveFormat.MAXIMUM_INVENTORY_BYTES));
                return null;
            }
            if (!name.startsWith(ZipArchiveFormat.WORLD_PREFIX)) {
                throw damaged("it holds an entry that is not part of the world", null);
            }
            String path = name.substring(ZipArchiveFormat.WORLD_PREFIX.length());
            if (!entry.isDirectory()) {
                return file(path);
            }
            if (data.read() >= 0) {
                throw damaged("the folder entry " + name + " holds data", null);
            }
            if (!path.isEmpty()) {
                folder(path);
            }
            return null;
        }

        private void folder(String name) throws IOException {
            String path = portable(PortablePath::validateDirectoryEntry, name);
            for (String folder = path; !folder.isEmpty(); folder = folder.substring(0, Math.max(0, folder.lastIndexOf('/')))) {
                String key = PortablePath.collisionKey(folder);
                if (fileKeys.contains(key)) {
                    throw damaged("it holds a folder and a file named " + folder, null);
                }
                folderKeys.add(key);
            }
            if (folderKeys.size() > WorldInventory.MAXIMUM_FILES) {
                throw damaged("it holds more folders than any world backup", null);
            }
            target.folder(path);
        }

        private String file(String name) throws IOException {
            String path = portable(PortablePath::validate, name);
            String key = PortablePath.collisionKey(path);
            if (folderKeys.contains(key)) {
                throw damaged("it holds a folder and a file named " + path, null);
            }
            if (!fileKeys.add(key)) {
                throw damaged("it holds " + path + " twice", null);
            }
            if (fileKeys.size() > manifest.sourceFileCount()) {
                throw damaged("it holds more files than its manifest lists", null);
            }
            return path;
        }

        void extract(String path, InputStream data) throws IOException {
            MessageDigest digest = Digests.sha256();
            byte[] buffer = new byte[BUFFER_BYTES];
            long size = 0;
            try (OutputStream output = target.file(path)) {
                for (int read = data.readNBytes(buffer, 0, buffer.length); read > 0;
                        read = data.readNBytes(buffer, 0, buffer.length)) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw interrupted();
                    }
                    advance(read);
                    output.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    size += read;
                }
            }
            extracted.put(path, new WorldInventory.Entry(path, size, Digests.hex(digest.digest())));
        }

        private synchronized void advance(int read) throws IOException {
            worldBytes += read;
            if (worldBytes > manifest.sourceByteCount()) {
                throw damaged("it holds more data than its manifest lists", null);
            }
            progress.accept(worldBytes);
        }

        void finish() throws ZipArchiveDamagedException {
            if (inventory == null) {
                throw damaged("it has no file list at its end, so it is probably cut short", null);
            }
            if (!ZipArchiveFormat.matches(inventory, manifest)) {
                throw damaged("its file list does not match its manifest", null);
            }
            for (WorldInventory.Entry expected : inventory.files()) {
                WorldInventory.Entry found = extracted.get(expected.path());
                if (!expected.equals(found)) {
                    throw damaged(expected.path() + (found == null ? " is missing" : " does not match its checksum"), null);
                }
            }
            if (extracted.size() != inventory.files().size()) {
                throw damaged("it holds files that its file list does not name", null);
            }
        }

        private static String portable(UnaryOperator<String> rule, String name) throws ZipArchiveDamagedException {
            try {
                return rule.apply(name);
            } catch (IllegalArgumentException exception) {
                throw damaged("it holds an entry that cannot be restored safely", exception);
            }
        }
    }
}
