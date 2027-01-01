package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.support.FileSystemSafety;
import dev.ishaanko.worldarchive.support.ParallelWork;
import dev.ishaanko.worldarchive.support.PathCollisions;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * One walk of a world folder. It refuses whatever another operating system could not restore, naming the path.
 *
 * @param hiddenWritesAfter the second of the save, on a disk that does not show the time of a write to an open file
 */
public record WorldTree(
        List<Folder> folders, List<SourceFile> files, long byteCount, FileTime newestModified,
        Optional<Instant> hiddenWritesAfter) {
    /** File times advance in steps of up to 16 ms on Windows, and of up to 2 seconds on FAT32 and other old disks. */
    private static final long CLOCK_STEP_MILLIS = 20;
    private static final long COARSE_CLOCK_STEP_MILLIS = 2_000;
    private static final int STATE_READERS = 8;
    private static final boolean MAC = System.getProperty("os.name").startsWith("Mac");

    /** Call it on the server thread right after a full save, so the game cannot write before every file is read. */
    public static WorldTree afterSave(Path world) throws IOException, InterruptedException {
        return afterSave(world, hidesWritesToOpenFiles(world));
    }

    static WorldTree afterSave(Path world, boolean hidesWrites) throws IOException, InterruptedException {
        Instant saved = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        // A write after the pause has a later time than the save's own writes.
        Thread.sleep(CLOCK_STEP_MILLIS);
        WorldTree listed = scan(world);
        if (listed.files.stream().allMatch(file -> file.state().modified().toInstant().getNano() == 0)) {
            Thread.sleep(COARSE_CLOCK_STEP_MILLIS);
        }
        if (hidesWrites) {
            // A region file holds the second of each chunk's last write, so later writes must fall in a later second.
            Thread.sleep(Duration.between(Instant.now(), saved.plusSeconds(1)));
        }
        SourceFile[] files = listed.files.toArray(SourceFile[]::new);
        ParallelWork.forEach(IntStream.range(0, files.length).boxed().toList(), STATE_READERS, index ->
                files[index] = new SourceFile(
                        files[index].path(), files[index].portablePath(), FileState.read(files[index])));
        return new WorldTree(listed.folders, List.of(files), listed.byteCount, listed.newestModified,
                hidesWrites ? Optional.of(saved) : Optional.empty());
    }

    /** macOS 15 shows the time of a write on exFAT and FAT only once the file is closed, and the game keeps it open. */
    private static boolean hidesWritesToOpenFiles(Path world) throws IOException {
        return MAC && Set.of("exfat", "msdos").contains(Files.getFileStore(world).type());
    }

    static WorldTree scan(Path world) throws IOException {
        Scanner scanner = new Scanner(world);
        Files.walkFileTree(world, scanner);
        scanner.folders.sort(Comparator
                .comparingInt((Folder folder) -> depth(folder.portablePath()))
                .thenComparing(Folder::portablePath));
        scanner.files.sort(Comparator.comparing(SourceFile::portablePath));
        return new WorldTree(
                scanner.folders, scanner.files, scanner.byteCount, scanner.newestModified, Optional.empty());
    }

    void requireUnchanged(WorldTree later) throws CaptureChangedException {
        if (!folders.equals(later.folders) || files.size() != later.files.size()) {
            throw changed("files or folders were added or removed");
        }
        for (int index = 0; index < files.size(); index++) {
            SourceFile expected = files.get(index);
            SourceFile observed = later.files.get(index);
            if (!expected.portablePath().equals(observed.portablePath())
                    || !expected.state().sameFile(observed.state())) {
                throw changed("\"" + observed.portablePath() + "\" was replaced or resized");
            }
        }
    }

    static CaptureChangedException changed(String detail) {
        return new CaptureChangedException(
                "The world changed while it was copied. Wait a moment, then try the backup again. Reason: " + detail);
    }

    private static int depth(String portablePath) {
        return portablePath.isEmpty()
                ? 0
                : (int) portablePath.chars().filter(character -> character == '/').count() + 1;
    }

    record Folder(String portablePath, Object fileKey, FileTime created) {
    }

    record SourceFile(Path path, String portablePath, FileState state) {
    }

    record FileState(Object fileKey, long size, FileTime modified, FileTime created) {
        static FileState of(BasicFileAttributes attributes) {
            return new FileState(
                    attributes.fileKey(),
                    attributes.size(),
                    attributes.lastModifiedTime(),
                    creationTime(attributes));
        }

        /** Reads the file itself, not a directory listing, which Windows updates late for open files. */
        static FileState read(SourceFile file) throws IOException {
            BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(
                        file.path(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException exception) {
                throw changed("\"" + file.portablePath() + "\" disappeared");
            }
            if (!attributes.isRegularFile()) {
                throw changed("\"" + file.portablePath() + "\" was replaced");
            }
            return of(attributes);
        }

        /** Same file and size; not the modification time, which a directory walk can report late. */
        boolean sameFile(FileState other) {
            return Objects.equals(fileKey, other.fileKey)
                    && size == other.size
                    && created.equals(other.created);
        }

        /** On macOS, setting an older modification time can move the creation time. */
        private static FileTime creationTime(BasicFileAttributes attributes) {
            return MAC ? FileTime.fromMillis(0) : attributes.creationTime();
        }
    }

    private static final class Scanner extends SimpleFileVisitor<Path> {
        private final Path world;
        private final List<Folder> folders = new ArrayList<>();
        private final List<SourceFile> files = new ArrayList<>();
        private final PathCollisions collisions = new PathCollisions();
        private long byteCount;
        private FileTime newestModified = FileTime.fromMillis(0);

        private Scanner(Path world) {
            this.world = world;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                throws IOException {
            requireNotInterrupted();
            Path relative = world.relativize(directory);
            boolean isWorld = relative.toString().isEmpty();
            if (!isWorld && isSkipped(relative, true)) {
                return FileVisitResult.SKIP_SUBTREE;
            }
            if (!FileSystemSafety.isOrdinaryDirectory(attributes)) {
                throw unsupported("\"" + relative + "\" is a link or a special folder."
                        + " Move it out of the world folder, then try again.");
            }
            String portable = isWorld ? "" : portable(relative);
            if (!isWorld) {
                register(portable, false);
            }
            folders.add(new Folder(portable, attributes.fileKey(), FileState.of(attributes).created()));
            requireCapacity();
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
            requireNotInterrupted();
            Path relative = world.relativize(file);
            if (isSkipped(relative, false)) {
                return FileVisitResult.CONTINUE;
            }
            if (!attributes.isRegularFile()) {
                throw unsupported("\"" + relative + "\" is a link or a special file."
                        + " Move it out of the world folder, then try again.");
            }
            String portable = portable(relative);
            register(portable, true);
            FileState state = FileState.of(attributes);
            if (state.size() > WorldInventory.MAXIMUM_BYTES - byteCount) {
                throw unsupported("It is larger than " + (WorldInventory.MAXIMUM_BYTES >> 40) + " TiB.");
            }
            files.add(new SourceFile(file, portable, state));
            byteCount += state.size();
            if (state.modified().compareTo(newestModified) > 0) {
                newestModified = state.modified();
            }
            requireCapacity();
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
            throw unreadable(file, failure);
        }

        @Override
        public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
            if (failure != null) {
                throw unreadable(directory, failure);
            }
            return FileVisitResult.CONTINUE;
        }

        private IOException unreadable(Path entry, IOException failure) {
            Path relative = world.relativize(entry);
            if (failure instanceof NoSuchFileException) {
                return changed("\"" + relative + "\" disappeared");
            }
            return new IOException(
                    "World entry \"" + relative + "\" could not be read: " + failure.getMessage(), failure);
        }

        private void register(String portable, boolean isFile) throws IOException {
            try {
                collisions.add(portable, isFile);
            } catch (IllegalArgumentException exception) {
                throw unsupported(exception.getMessage() + ". Rename one of them, then try again.");
            }
        }

        private void requireCapacity() throws IOException {
            if (files.size() > WorldInventory.MAXIMUM_FILES || folders.size() > WorldInventory.MAXIMUM_FILES) {
                throw unsupported("It has more than " + WorldInventory.MAXIMUM_FILES + " files or folders.");
            }
        }

        private static String portable(Path relative) throws IOException {
            try {
                return PortablePath.fromRelativePath(relative);
            } catch (IllegalArgumentException exception) {
                throw unsupported(exception.getMessage() + ". Rename or remove it, then try again.");
            }
        }

        /** Git cannot store an entry named {@code .git}, at any depth. */
        private static boolean isSkipped(Path relative, boolean isFolder) {
            String name = relative.getFileName().toString();
            if (name.equalsIgnoreCase(".git")) {
                return true;
            }
            return relative.getNameCount() == 1
                    && (name.equalsIgnoreCase(".worldarchive")
                            || !isFolder && name.equalsIgnoreCase("session.lock"));
        }

        private static IOException unsupported(String reason) {
            return new IOException("This world cannot be backed up. " + reason);
        }

        private static void requireNotInterrupted() throws InterruptedIOException {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("World capture was interrupted");
            }
        }
    }
}
