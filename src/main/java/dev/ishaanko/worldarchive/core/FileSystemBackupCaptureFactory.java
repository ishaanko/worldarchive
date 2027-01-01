package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.core.WorldTree.FileState;
import dev.ishaanko.worldarchive.core.WorldTree.Folder;
import dev.ishaanko.worldarchive.core.WorldTree.SourceFile;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.CaptureProgressListener;
import dev.ishaanko.worldarchive.model.GameVersionStamp;
import dev.ishaanko.worldarchive.support.Digests;
import dev.ishaanko.worldarchive.support.FileSystemSafety;
import dev.ishaanko.worldarchive.support.Observers;
import dev.ishaanko.worldarchive.support.ParallelWork;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Copies a world into a private folder and proves the copy matches the world. A capture that sees a change tries again
 * and copies only the files that changed.
 */
public final class FileSystemBackupCaptureFactory {
    private static final int MAXIMUM_ATTEMPTS = 3;
    private static final int REGION_TABLE_BYTES = 4_096;
    private static final Duration RECENT = Duration.ofSeconds(10);
    private static final int WORKERS = Math.min(4, Runtime.getRuntime().availableProcessors());
    private final CaptureWorkspace workspace;
    private final Optional<GameVersionStamp> gameVersion;
    private final SourceCaptureObserver observer;

    /** The captures that copy each world, by its real folder. Guarded by itself. */
    private final Map<Path, Set<CopyMark>> copying = new HashMap<>();

    public FileSystemBackupCaptureFactory(
            Path captureDirectory,
            Optional<GameVersionStamp> gameVersion,
            SourceCaptureObserver observer) {
        this.workspace = new CaptureWorkspace(captureDirectory);
        this.gameVersion = gameVersion;
        this.observer = observer;
    }

    public CapturedBackup capture(
            CreateBackupRequest request,
            WorldSaver saver,
            CopyMark mark,
            BackupId backupId,
            Instant createdAt,
            Optional<WorldInventory> previousInventory,
            CaptureProgressListener progressListener)
            throws IOException, InterruptedException {
        Path world = realWorld(request.worldDirectory());
        CaptureWorkspace.Lease lease = workspace.open(world, backupId);
        try {
            Copy copy = new Copy(world, saver, mark, lease.path(), progressListener);
            WorldInventory inventory = copy.untilStable();
            BackupManifest manifest = BackupManifest.create(
                    backupId,
                    request.worldId(),
                    request.worldName(),
                    request.label(),
                    createdAt,
                    request.trigger(),
                    inventory.fileCount(),
                    inventory.byteCount(),
                    previousInventory.map(inventory::changedFilesSince).orElse(inventory.fileCount()),
                    inventory.contentSha256(),
                    inventory.inventorySha256(),
                    gameVersion);
            return new CapturedBackup(new BackupCapture(lease.path(), manifest, inventory), copy.stagedFolders, lease);
        } catch (IOException | InterruptedException | RuntimeException | Error failure) {
            lease.closeAfterFailure(failure);
            throw failure;
        }
    }

    /**
     * The game calls this before a server loads a world: the server saves the world as it starts, and a capture that
     * still copies it would see those writes. A capture that is not done by then fails, unless it copies a save.
     *
     * @return false when the limit passed first
     */
    public boolean awaitNotCopying(Path world, Duration limit) throws InterruptedException {
        Path real = copyKey(world);
        long deadline = System.nanoTime() + limit.toNanos();
        synchronized (copying) {
            try {
                while (copying.containsKey(real)) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        return false;
                    }
                    TimeUnit.NANOSECONDS.timedWait(copying, left);
                }
                return true;
            } finally {
                copying.getOrDefault(real, Set.of()).forEach(mark -> mark.worldOpenedAgain = true);
            }
        }
    }

    /** Counts the world as being copied until the mark is closed, also while a capture waits for its turn. */
    public CopyMark markCopying(Path worldDirectory) {
        CopyMark mark = new CopyMark(copyKey(worldDirectory));
        synchronized (copying) {
            copying.computeIfAbsent(mark.world, ignored -> new HashSet<>()).add(mark);
        }
        return mark;
    }

    public final class CopyMark implements WorldOperationGate.Permit {
        private final Path world;
        private volatile boolean worldOpenedAgain;

        private CopyMark(Path world) {
            this.world = world;
        }

        private void requireWorldStillClosed() throws IOException {
            if (worldOpenedAgain) {
                throw new IOException(
                        "The world was opened again while WorldArchive still copied it. Try the backup again.");
            }
        }

        @Override
        public void close() {
            synchronized (copying) {
                Set<CopyMark> marks = copying.get(world);
                if (marks != null && marks.remove(this) && marks.isEmpty()) {
                    copying.remove(world);
                    copying.notifyAll();
                }
            }
        }
    }

    /** The real folder, so a link or another letter case on Windows names the same world. */
    private static Path copyKey(Path world) {
        try {
            return world.toRealPath();
        } catch (IOException missing) {
            return world.toAbsolutePath().normalize();
        }
    }

    ExitRecord beginExitRecord(BackupId backupId) throws IOException {
        return workspace.beginExitRecord(backupId);
    }

    /** Returns the exit backups that ended games did not finish. No other game instance finishes them now. */
    public List<ExitRecord> removeAbandonedCaptures() throws IOException {
        return workspace.removeAbandoned();
    }

    /** The private copy of an earlier game does not hold what was captured, so no backup may be made from it. */
    public static final class DamagedCopyException extends IOException {
        private DamagedCopyException(String path) {
            super("The copy of the world is damaged: " + path);
        }
    }

    /** Reads every file again: after a power loss, a file can miss what was written to it last. */
    void requireIntact(BackupCapture copy, CaptureProgressListener listener) throws IOException, InterruptedException {
        ByteProgress progress = new ByteProgress(listener, copy.inventory().byteCount());
        ParallelWork.forEach(copy.inventory().files(), WORKERS, file -> {
            Path path = PortablePath.resolveInside(copy.worldDirectory(), file.path());
            try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                if (!copyAndHash(input, OutputStream.nullOutputStream()).equals(new Digest(file.size(), file.sha256()))) {
                    throw new DamagedCopyException(file.path());
                }
            } catch (NoSuchFileException missing) {
                throw new DamagedCopyException(file.path());
            }
            progress.add(file.size());
        });
    }

    private static Path realWorld(Path world) throws IOException {
        try {
            return world.toRealPath();
        } catch (NoSuchFileException exception) {
            throw new IOException("The world folder " + world + " does not exist", exception);
        }
    }

    private final class Copy {
        private final Path world;
        private final WorldSaver saver;
        private final CopyMark mark;
        private final Path staging;
        private final CaptureProgressListener listener;
        private final Map<String, CopiedFile> copies = new ConcurrentHashMap<>();
        private final Set<String> stagedFolders = new HashSet<>();

        private Copy(
                Path world, WorldSaver saver, CopyMark mark, Path staging, CaptureProgressListener listener) {
            this.world = world;
            this.saver = saver;
            this.mark = mark;
            this.staging = staging;
            this.listener = listener;
        }

        private WorldInventory untilStable() throws IOException, InterruptedException {
            CaptureChangedException lastChange = null;
            for (int attempt = 0; attempt < MAXIMUM_ATTEMPTS; attempt++) {
                try {
                    Optional<WorldTree> saved = saver.save();
                    return saved.isPresent() ? copySaved(saved.get()) : copyClosed();
                } catch (CaptureChangedException exception) {
                    lastChange = exception;
                }
            }
            throw lastChange;
        }

        /**
         * The copy holds the world as of the save. A write after a file's copy does no harm, so the files that the
         * game still writes while autosave is paused go first: all but the region files, and those that the save has
         * just written before the others, because the game writes the same ones again.
         */
        private WorldInventory copySaved(WorldTree saved) throws IOException, InterruptedException {
            matchFolders(saved);
            ByteProgress progress = new ByteProgress(listener, saved.byteCount());
            Comparator<SourceFile> newestFirst =
                    Comparator.comparing((SourceFile file) -> file.state().modified()).reversed();
            for (List<SourceFile> turn : turns(saved.files().stream().sorted(newestFirst))) {
                ParallelWork.forEach(turn, WORKERS, file -> copyAsSaved(file, saved.hiddenWritesAfter(), progress));
            }
            return inventory(saved);
        }

        /**
         * All files of a turn are copied before the next turn starts. "._a" holds what macOS keeps about "a" on exFAT
         * and FAT drives. It goes last, because macOS 26 deletes it when "a" is created after it.
         */
        private static Collection<List<SourceFile>> turns(Stream<SourceFile> files) {
            return files.collect(Collectors.groupingBy(file -> {
                if (file.path().getFileName().toString().startsWith("._")) {
                    return 2;
                }
                return file.path().getParent().endsWith("region") ? 1 : 0;
            }, TreeMap::new, Collectors.toList())).values();
        }

        /** Read twice, because a file that the game keeps open can show a write late in its time. */
        private void copyAsSaved(SourceFile file, Optional<Instant> hiddenWritesAfter, ByteProgress progress)
                throws IOException, InterruptedException {
            boolean hidesWrites = hiddenWritesAfter.isPresent() && file.portablePath().endsWith(".mca");
            CopiedFile existing = copies.get(file.portablePath());
            if (hidesWrites || existing == null || !existing.source().equals(file.state())) {
                Instant statedAt = Instant.now();
                Digest copied = copy(file);
                if (!read(file).equals(copied)
                        || !FileState.read(file).equals(file.state())
                        || copied.size() != file.state().size()
                        || hidesWrites && chunkWrittenAfter(hiddenWritesAfter.get(), file)) {
                    throw written(file);
                }
                copies.put(file.portablePath(),
                        new CopiedFile(file.state(), statedAt, copied.size(), copied.sha256()));
            }
            progress.add(file.state().size());
        }

        /** The second 4 KiB of a region file hold when each chunk was written, in seconds. */
        private boolean chunkWrittenAfter(Instant save, SourceFile file) throws IOException {
            byte[] header;
            try (InputStream copy = Files.newInputStream(PortablePath.resolveInside(staging, file.portablePath()))) {
                header = copy.readNBytes(2 * REGION_TABLE_BYTES);
            }
            // A later time than now is not from this game: the clock was wrong when the chunk was written.
            long now = Instant.now().getEpochSecond();
            IntBuffer times = ByteBuffer.wrap(header).asIntBuffer();
            return IntStream.range(REGION_TABLE_BYTES / Integer.BYTES, times.limit())
                    .mapToLong(index -> Integer.toUnsignedLong(times.get(index)))
                    .anyMatch(written -> written > save.getEpochSecond() && written <= now);
        }

        private WorldInventory copyClosed() throws IOException, InterruptedException {
            mark.requireWorldStillClosed();
            SessionLock sessionLock = new SessionLock(world);
            Optional<FileState> lockBefore = sessionLock.state();
            sessionLock.requireNotHeldByAnotherProcess();
            WorldTree before = WorldTree.scan(world);
            matchFolders(before);
            ByteProgress progress = new ByteProgress(listener, before.byteCount());
            for (List<SourceFile> turn : turns(before.files().stream())) {
                ParallelWork.forEach(turn, WORKERS, file -> copyIfStale(file, progress));
            }
            before.requireUnchanged(WorldTree.scan(world));
            FileTime newestWindow = recentSince(before.newestModified());
            ParallelWork.forEach(before.files(), WORKERS, file -> verify(file, newestWindow));
            if (!sessionLock.state().equals(lockBefore)) {
                throw WorldTree.changed("a game opened the world");
            }
            sessionLock.requireNotHeldByAnotherProcess();
            mark.requireWorldStillClosed();
            return inventory(before);
        }

        private WorldInventory inventory(WorldTree tree) {
            return WorldInventory.create(tree.files().stream()
                    .map(file -> copies.get(file.portablePath()).entry(file.portablePath()))
                    .toList());
        }

        private void matchFolders(WorldTree tree) throws IOException {
            Set<String> files = new HashSet<>();
            tree.files().forEach(file -> files.add(file.portablePath()));
            for (String copied : List.copyOf(copies.keySet())) {
                if (!files.contains(copied)) {
                    Files.deleteIfExists(PortablePath.resolveInside(staging, copied));
                    copies.remove(copied);
                }
            }
            Set<String> folders = new HashSet<>();
            tree.folders().forEach(folder -> folders.add(folder.portablePath()));
            List<String> removed = stagedFolders.stream()
                    .filter(folder -> !folders.contains(folder))
                    .sorted(Comparator.reverseOrder())
                    .toList();
            for (String folder : removed) {
                FileSystemSafety.deleteTree(PortablePath.resolveInside(staging, folder));
                stagedFolders.remove(folder);
            }
            for (Folder folder : tree.folders()) {
                if (!folder.portablePath().isEmpty() && stagedFolders.add(folder.portablePath())) {
                    Files.createDirectory(PortablePath.resolveInside(staging, folder.portablePath()));
                }
            }
        }

        private void copyIfStale(SourceFile file, ByteProgress progress)
                throws IOException, InterruptedException {
            CopiedFile existing = copies.get(file.portablePath());
            if (existing != null && existing.source().equals(FileState.read(file))) {
                progress.add(existing.size());
                return;
            }
            Instant statedAt = Instant.now();
            FileState source = FileState.read(file);
            Digest copied = copy(file);
            if (copied.size() != source.size()) {
                throw written(file);
            }
            copies.put(file.portablePath(), new CopiedFile(source, statedAt, copied.size(), copied.sha256()));
            progress.add(copied.size());
        }

        private Digest copy(SourceFile file) throws IOException, InterruptedException {
            // The copy overwrites the staged file, so no entry may vouch for it until the new copy is complete.
            copies.remove(file.portablePath());
            Path relative = Path.of(file.portablePath());
            observer.beforeFileCopy(relative);
            Digest copied;
            try (InputStream input = Files.newInputStream(file.path(), LinkOption.NOFOLLOW_LINKS);
                    OutputStream output = Files.newOutputStream(
                            PortablePath.resolveInside(staging, file.portablePath()),
                            StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING,
                            StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS)) {
                copied = copyAndHash(input, output);
            } catch (NoSuchFileException exception) {
                throw file.path().toString().equals(exception.getFile())
                        ? WorldTree.changed("\"" + file.portablePath() + "\" disappeared")
                        : exception;
            }
            observer.afterFileCopy(relative);
            return copied;
        }

        private static Digest read(SourceFile file) throws IOException {
            try (InputStream input = Files.newInputStream(file.path(), LinkOption.NOFOLLOW_LINKS)) {
                return copyAndHash(input, OutputStream.nullOutputStream());
            } catch (NoSuchFileException exception) {
                throw WorldTree.changed("\"" + file.portablePath() + "\" disappeared");
            }
        }

        private static CaptureChangedException written(SourceFile file) {
            return WorldTree.changed("\"" + file.portablePath() + "\" was written");
        }

        /** The game can write a file twice within one timestamp tick, so a recent file is read again. */
        private void verify(SourceFile file, FileTime newestWindow) throws IOException {
            CopiedFile copy = copies.get(file.portablePath());
            Instant statedAt = Instant.now();
            FileState now = FileState.read(file);
            if (now.equals(copy.source()) && !copy.recent(newestWindow)) {
                return;
            }
            Digest current = read(file);
            if (!FileState.read(file).equals(now) || !current.matches(copy)) {
                copies.remove(file.portablePath());
                throw written(file);
            }
            copies.put(file.portablePath(), new CopiedFile(now, statedAt, copy.size(), copy.sha256()));
        }
    }

    /** An extreme timestamp counts every file as recent. */
    private static FileTime recentSince(FileTime newest) {
        try {
            return FileTime.from(newest.toInstant().minus(RECENT));
        } catch (DateTimeException exception) {
            return FileTime.fromMillis(Long.MIN_VALUE);
        }
    }

    private static Digest copyAndHash(InputStream input, OutputStream output) throws IOException {
        MessageDigest digest = Digests.sha256();
        byte[] buffer = new byte[Digests.COPY_BUFFER_BYTES];
        long size = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("World capture was interrupted");
            }
            output.write(buffer, 0, read);
            digest.update(buffer, 0, read);
            size += read;
            if (size > WorldInventory.MAXIMUM_BYTES) {
                throw new IOException("A world file is larger than WorldArchive can back up");
            }
        }
        return new Digest(size, Digests.hex(digest.digest()));
    }

    private record Digest(long size, String sha256) {
        boolean matches(CopiedFile copy) {
            return size == copy.size() && sha256.equals(copy.sha256());
        }
    }

    /** @param statedAt the clock just before the file was copied or read again */
    private record CopiedFile(FileState source, Instant statedAt, long size, String sha256) {
        /** The clock covers a file dated in the future, which moves the newest time ahead. */
        boolean recent(FileTime newestWindow) {
            FileTime modified = source.modified();
            return modified.compareTo(newestWindow) >= 0
                    || modified.toInstant().compareTo(statedAt.minus(RECENT)) >= 0;
        }

        WorldInventory.Entry entry(String portablePath) {
            return new WorldInventory.Entry(portablePath, size, sha256);
        }
    }

    private static final class ByteProgress {
        private final CaptureProgressListener listener;
        private final long total;

        // Guarded by this.
        private long completed;

        private ByteProgress(CaptureProgressListener listener, long total) {
            this.listener = listener;
            this.total = total;
            Observers.safely(() -> listener.onProgress(0, total));
        }

        private synchronized void add(long bytes) {
            completed = Math.min(total, completed + bytes);
            Observers.safely(() -> listener.onProgress(completed, total));
        }
    }
}
