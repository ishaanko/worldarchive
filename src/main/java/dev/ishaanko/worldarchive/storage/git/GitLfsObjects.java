package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.support.AtomicFiles;
import dev.ishaanko.worldarchive.support.Digests;
import dev.ishaanko.worldarchive.support.ParallelWork;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * The Git LFS objects of one repository. An object that turns out damaged is set aside at once: left in place, a download
 * would skip it and the next backup would reuse it.
 */
final class GitLfsObjects {
    /** A flush mostly waits for the disk, and one write of the disk's journal can serve all that wait for it. */
    private static final int FLUSHES = 128;
    private static final int BUFFER_BYTES = 64 * 1_024;
    private final Path objects;
    private final Path temporary;
    /** Two writers of one object must not both move it: Windows refuses to replace a file that is being read. */
    private final Object placing = new Object();
    private final Set<Path> placed = ConcurrentHashMap.newKeySet();

    GitLfsObjects(GitRepository repository) {
        this.objects = repository.directory().resolve("lfs").resolve("objects");
        this.temporary = repository.temporaryFolder();
    }

    Path root() {
        return objects;
    }

    Path path(String sha256) {
        return objects.resolve(sha256.substring(0, 2)).resolve(sha256.substring(2, 4)).resolve(sha256);
    }

    boolean hasSize(GitLfsPointer pointer) throws IOException {
        try {
            BasicFileAttributes attributes = Files.readAttributes(
                    path(pointer.sha256()), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attributes.isRegularFile() && attributes.size() == pointer.size();
        } catch (NoSuchFileException exception) {
            return false;
        }
    }

    /** The objects that are missing or cut short here. */
    List<GitLfsPointer> lost(Set<GitLfsPointer> objects) {
        return objects.stream().filter(object -> {
            try {
                return !hasSize(object);
            } catch (IOException unreadable) {
                return true;
            }
        }).toList();
    }

    void requireSize(GitLfsPointer pointer) throws IOException, GitStorageException {
        if (!hasSize(pointer)) {
            throw missing(pointer);
        }
    }

    /** Copies the object while proving that its bytes match the pointer. */
    void copyTo(GitLfsPointer pointer, OutputStream target) throws IOException, InterruptedException, GitStorageException {
        requireSize(pointer);
        String sha256;
        try (InputStream input = Files.newInputStream(path(pointer.sha256()), LinkOption.NOFOLLOW_LINKS)) {
            sha256 = copy(input, target);
        }
        if (!sha256.equals(pointer.sha256())) {
            throw discarded(pointer);
        }
    }

    /** The object's bytes, proven to match the pointer. */
    ByteBuffer read(GitLfsPointer pointer, Arena arena) throws IOException, GitStorageException {
        requireSize(pointer);
        Optional<ByteBuffer> bytes = read(path(pointer.sha256()), pointer.size(), arena);
        if (bytes.isEmpty() || !Digests.sha256(bytes.get()).equals(pointer.sha256())) {
            throw discarded(pointer);
        }
        return bytes.get();
    }

    /** A whole file outside the Java heap, which the game needs for itself; empty when it has another size. */
    static Optional<ByteBuffer> read(Path file, long size, Arena arena) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() != size) {
                return Optional.empty();
            }
            ByteBuffer bytes = arena.allocate(size).asByteBuffer();
            while (bytes.hasRemaining()) {
                if (channel.read(bytes) < 0) {
                    return Optional.empty();
                }
            }
            return Optional.of(bytes.flip());
        }
    }

    /** Stores a captured file whole, unless an object of its size is there. */
    void store(Path source, String name, GitLfsPointer pointer)
            throws IOException, InterruptedException, GitStorageException {
        if (hasSize(pointer)) {
            return;
        }
        place(pointer, channel -> {
            try (InputStream input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                if (!copy(input, Channels.newOutputStream(channel)).equals(pointer.sha256())) {
                    throw new GitStorageException("The captured file " + name + " changed. Try the backup again.");
                }
            }
        });
    }

    /** Leaves an object with exactly these bytes, proven by reading it back; one that rotted is written again. */
    void store(ByteBuffer bytes, GitLfsPointer pointer) throws IOException, InterruptedException, GitStorageException {
        if (holds(pointer, bytes)) {
            return;
        }
        synchronized (placing) {
            if (hasSize(pointer) && !holds(pointer, bytes)) {
                setAside(path(pointer.sha256()));
            }
        }
        place(pointer, channel -> {
            for (ByteBuffer remaining = bytes.duplicate(); remaining.hasRemaining();) {
                channel.write(remaining);
            }
        });
        if (!holds(pointer, bytes)) {
            throw missing(pointer);
        }
    }

    private boolean holds(GitLfsPointer pointer, ByteBuffer bytes) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            return read(path(pointer.sha256()), pointer.size(), arena).filter(bytes::equals).isPresent();
        } catch (NoSuchFileException exception) {
            return false;
        }
    }

    @FunctionalInterface
    interface Content {
        void writeTo(FileChannel channel) throws IOException, InterruptedException, GitStorageException;
    }

    /**
     * Never shows a partial object: the bytes are flushed to disk before the object gets its name. The name itself is
     * only safe after {@link #placing}, once for all objects because each flush of a folder waits for the disk.
     */
    void place(GitLfsPointer pointer, Content content) throws IOException, InterruptedException, GitStorageException {
        Files.createDirectories(temporary);
        Path partial = temporary.resolve("lfs-" + UUID.randomUUID());
        try {
            try (FileChannel channel = FileChannel.open(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                content.writeTo(channel);
                channel.force(true);
            }
            Path target = path(pointer.sha256());
            Files.createDirectories(target.getParent());
            synchronized (placing) {
                if (hasSize(pointer)) {
                    return;
                }
                Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                placed.add(target);
            }
        } finally {
            Files.deleteIfExists(partial);
        }
    }

    /** Runs work that places objects and flushes their names, however the work ends: the next backup reuses them. */
    <T> T placing(GitInterruptibleOperation<T> work) throws IOException, InterruptedException, GitStorageException {
        return thenFlush(work, this::flushPlaced);
    }

    /** Runs a download and flushes what it added, however it ends, because Git LFS does not. */
    <T> T downloading(GitInterruptibleOperation<T> download)
            throws IOException, InterruptedException, GitStorageException {
        Map<Path, Long> before = sizes();
        return thenFlush(download, () -> flushAddedSince(before));
    }

    /** A cancel comes out as a cancel, also one that arrives while a failed work's objects are flushed. */
    private static <T> T thenFlush(GitInterruptibleOperation<T> work, Closeable flush)
            throws IOException, InterruptedException, GitStorageException {
        InterruptedException cancelled = new InterruptedException("Storing Git LFS objects was cancelled");
        T result;
        try (flush) {
            result = work.run();
        } catch (IOException | GitStorageException failure) {
            if (Thread.interrupted()) {
                cancelled.addSuppressed(failure);
                throw cancelled;
            }
            throw failure;
        }
        if (Thread.interrupted()) {
            throw cancelled;
        }
        return result;
    }

    /** @return the objects whose names are safe now */
    Set<Path> flushPlaced() throws IOException {
        Set<Path> flushed = Set.copyOf(placed);
        forEachUninterrupted(foldersOf(flushed), AtomicFiles::flushDirectory);
        placed.removeAll(flushed);
        return flushed;
    }

    Set<Path> flushAddedSince(Map<Path, Long> before) throws IOException {
        Set<Path> added = new HashSet<>();
        sizes().forEach((object, size) -> {
            if (!size.equals(before.get(object))) {
                added.add(object);
            }
        });
        forEachUninterrupted(added, GitLfsObjects::force);
        forEachUninterrupted(foldersOf(added), AtomicFiles::flushDirectory);
        return added;
    }

    private Set<Path> foldersOf(Set<Path> added) {
        Set<Path> folders = new HashSet<>();
        Path repository = objects.getParent().getParent();
        for (Path object : added) {
            for (Path folder = object.getParent(); folder.startsWith(repository); folder = folder.getParent()) {
                folders.add(folder);
            }
        }
        return folders;
    }

    /** An interrupt closes the files being flushed, so the flush starts again; the interrupt is set again at the end. */
    private static void forEachUninterrupted(Set<Path> paths, ParallelWork.Task<Path, RuntimeException> flush)
            throws IOException {
        boolean interrupted = Thread.interrupted();
        try {
            while (true) {
                try {
                    ParallelWork.forEach(paths, FLUSHES, flush);
                    return;
                } catch (InterruptedException cancelled) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    Map<Path, Long> sizes() throws IOException {
        Map<Path, Long> sizes = new HashMap<>();
        if (!Files.isDirectory(objects, LinkOption.NOFOLLOW_LINKS)) {
            return sizes;
        }
        Files.walkFileTree(objects, Set.of(), 3, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile()) {
                    sizes.put(file, attributes.size());
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return sizes;
    }

    /**
     * Also removes the folders that are empty now or were left empty before. Almost every object has a folder of its own,
     * so folders without one would soon be most of what a walk of the repository reads.
     */
    void deleteAllExcept(Set<String> kept) throws IOException {
        try {
            emptied(objects, 2, kept);
        } catch (UncheckedIOException exception) {
            throw exception.getCause();
        }
    }

    private static boolean emptied(Path folder, int levels, Set<String> kept) throws IOException {
        List<Path> entries;
        try (Stream<Path> listed = Files.list(folder)) {
            entries = listed.toList();
        }
        boolean empty = true;
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            if (levels > 0 && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                empty &= emptied(entry, levels - 1, kept) && deletedFolder(entry);
            } else if (GitRepository.isSha256(name) && !kept.contains(name)
                    && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(entry);
            } else {
                empty = false;
            }
        }
        return empty;
    }

    /** Windows can refuse while another program uses the folder; the next compaction tries again. */
    private static boolean deletedFolder(Path folder) {
        try {
            Files.deleteIfExists(folder);
            return true;
        } catch (IOException inUse) {
            return false;
        }
    }

    /** The next write to the repository empties the temporary folder. */
    private void setAside(Path object) throws IOException {
        Files.createDirectories(temporary);
        try {
            Files.move(object, temporary.resolve("damaged-" + UUID.randomUUID()), StandardCopyOption.ATOMIC_MOVE);
        } catch (NoSuchFileException alreadyGone) {
            // Another worker found the same damage.
        }
    }

    /** Windows flushes only through a handle that may write; elsewhere reading is enough. */
    private static void force(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        } catch (AccessDeniedException readOnly) {
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            }
        }
    }

    /** @return the SHA-256 of what was copied */
    private static String copy(InputStream input, OutputStream target) throws IOException, InterruptedException {
        MessageDigest digest = Digests.sha256();
        byte[] buffer = new byte[BUFFER_BYTES];
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (Thread.interrupted()) {
                throw new InterruptedException("Copying a Git LFS object was cancelled");
            }
            digest.update(buffer, 0, read);
            target.write(buffer, 0, read);
        }
        return Digests.hex(digest.digest());
    }

    private GitStorageException discarded(GitLfsPointer pointer) {
        GitStorageException damaged = missing(pointer);
        try {
            setAside(path(pointer.sha256()));
        } catch (IOException failure) {
            damaged.addSuppressed(failure);
        }
        return damaged;
    }

    private static GitStorageException missing(GitLfsPointer pointer) {
        return new GitDamagedObjectException(pointer);
    }
}
