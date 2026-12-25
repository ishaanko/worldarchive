package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.storage.zip.ZipArchiveReader.Contents;
import dev.ishaanko.worldarchive.storage.zip.ZipArchiveReader.Target;
import dev.ishaanko.worldarchive.support.Digests;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The archives under one root, as {@code <root>/<world id>/<archive>.zip}. A world's folder may be a link to another drive. */
public final class ZipBackupStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final int WRITE_PERCENT = 80;
    private static final long FULL_DRIVE_BYTES = 16L << 20;
    private static final LongConsumer NO_PROGRESS = _ -> { };
    private static final String MISSING_CHECKSUM =
            "The checksum file (.sha256) of this ZIP backup is missing or unreadable; the backup itself is fine.";
    private static final String CUT_END = "The end of this ZIP backup is missing or cut short, and its checksum"
            + " file (.sha256) is gone, so other ZIP programs cannot open it. WorldArchive can still restore it.";
    private static final Comparator<ZipBackupArtifact> NEWEST_FIRST = Comparator
            .comparing((ZipBackupArtifact artifact) -> artifact.manifest().createdAt())
            .thenComparing(artifact -> artifact.manifest().backupId())
            .reversed();

    private final Path root;
    private final FolderOrigin rootOrigin;

    public ZipBackupStore(Path root, FolderOrigin rootOrigin) {
        this.root = root.toAbsolutePath().normalize();
        this.rootOrigin = rootOrigin;
    }

    public Path root() {
        return root;
    }

    /** Whether a listing sees every backup the root may hold; false while its drive is away. */
    public boolean rootListable() {
        return rootOrigin.listable(root);
    }

    public static String archiveFilename(BackupManifest manifest) {
        return ManagedZipArchive.filename(manifest);
    }

    public ZipBackupArtifact create(BackupCapture capture, LongConsumer progress) throws IOException {
        if (!ZipArchiveFormat.matches(capture.inventory(), capture.manifest())) {
            throw new ZipBackupException(
                    "The prepared copy of the world does not match its backup manifest. Try the backup again.");
        }
        ManagedZipArchive archive = ManagedZipArchive.of(root, capture.manifest());
        ZipFolder folder = openFolder(archive);
        return folder.locked(() -> {
            folder.sweep();
            // Only a game that ended before it recorded the backup leaves its archive behind.
            if (Files.exists(archive.archive(), LinkOption.NOFOLLOW_LINKS)) {
                ZipVerification existing = verify(archive.archive());
                if (!existing.valid() || !existing.manifest().equals(Optional.of(capture.manifest()))) {
                    throw new ZipBackupException("The ZIP folder already holds a damaged file for this backup, "
                            + archive.name() + ". Verify says what is wrong with it.");
                }
                return new ZipBackupArtifact(capture.manifest(), archive.archive());
            }
            try {
                writeAndPublish(capture, archive, progress);
            } catch (IOException failure) {
                throw ZipFolder.deleteAfterFailure(explainWriteFailure(archive, failure), archive.partial());
            } catch (RuntimeException failure) {
                throw ZipFolder.deleteAfterFailure(failure, archive.partial());
            }
            return new ZipBackupArtifact(capture.manifest(), archive.archive());
        });
    }

    private static void writeAndPublish(BackupCapture capture, ManagedZipArchive archive, LongConsumer progress)
            throws IOException {
        long total = capture.manifest().sourceByteCount();
        ZipArchiveWriter.write(capture, archive.partial(),
                written -> progress.accept(Math.min(written, total) * WRITE_PERCENT / 100));
        Contents contents = ZipArchiveReader.read(archive.partial(), Target.NONE,
                checked -> progress.accept(total - (total - checked) * (100 - WRITE_PERCENT) / 100));
        if (!contents.complete() || !contents.manifest().equals(capture.manifest())) {
            throw new ZipArchiveDamagedException("The ZIP backup is damaged: it is not the archive that was written.");
        }
        ZipFolder.publish(archive, contents.archiveSha256());
    }

    private static IOException explainWriteFailure(ManagedZipArchive archive, IOException failure) {
        if (Thread.currentThread().isInterrupted()) {
            return failure;
        }
        if (failure instanceof ZipArchiveDamagedException) {
            return new ZipBackupException("The new ZIP backup did not pass its check, so it was not kept. "
                    + failure.getMessage() + " Try the backup again.", failure);
        }
        if (failure instanceof ZipBackupException) {
            return failure;
        }
        Path root = archive.folder().getParent();
        if (freeSpace(archive.folder()) < FULL_DRIVE_BYTES) {
            return new ZipBackupException("The drive of the ZIP folder " + root
                    + " is full. Free some space or choose another ZIP folder.", failure);
        }
        return new ZipBackupException("The ZIP backup could not be written to " + root
                + " (" + ZipBackupException.reason(failure) + ").", failure);
    }

    private static long freeSpace(Path folder) {
        try {
            return Files.getFileStore(folder).getUsableSpace();
        } catch (IOException exception) {
            return Long.MAX_VALUE;
        }
    }

    /** Reads only the start of each archive; one that cannot be read is logged and left out, so it hides no other. */
    public List<ZipBackupArtifact> listArchives() throws IOException {
        List<ZipBackupArtifact> artifacts = new ArrayList<>();
        for (Path folder : worldFolders()) {
            for (Path file : archiveFiles(folder)) {
                readArchive(file).ifPresent(artifacts::add);
            }
        }
        artifacts.sort(NEWEST_FIRST);
        return List.copyOf(artifacts);
    }

    /** Opens no archive, which a sync client such as OneDrive would answer with a download. */
    public List<ZipArchiveSize> listSizes(WorldId worldId) throws IOException {
        Path folder = root.resolve(worldId.toString());
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        List<ZipArchiveSize> sizes = new ArrayList<>();
        for (Path file : archiveFiles(folder)) {
            BackupId backupId = ManagedZipArchive.backupId(file.getFileName().toString()).orElseThrow();
            Path checksum = file.resolveSibling(file.getFileName() + ManagedZipArchive.CHECKSUM_SUFFIX);
            long checksumBytes = Files.isRegularFile(checksum, LinkOption.NOFOLLOW_LINKS) ? Files.size(checksum) : 0;
            sizes.add(new ZipArchiveSize(backupId, file, Files.size(file) + checksumBytes));
        }
        return List.copyOf(sizes);
    }

    /** Reports damage as problems; an archive that cannot be read at all, as on a drive that is away, throws. */
    public ZipVerification verify(Path archivePath) throws IOException {
        ManagedZipArchive archive;
        try {
            archive = ManagedZipArchive.resolve(root, archivePath);
        } catch (ZipBackupException exception) {
            return ZipVerification.failed(exception.getMessage());
        }
        if (Files.notExists(archive.archive(), LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(archive.folder())) {
            return ZipVerification.failed("The ZIP backup file " + archive.name() + " is missing.");
        }
        Contents contents;
        try {
            contents = ZipArchiveReader.read(archive.archive(), Target.NONE, NO_PROGRESS);
        } catch (ZipArchiveDamagedException damaged) {
            return ZipVerification.failed(damaged.getMessage());
        }
        Optional<String> recorded = ZipFolder.readChecksum(archive.checksum());
        List<String> problems = problems(archive, contents, recorded);
        List<String> warnings = new ArrayList<>();
        if (recorded.isEmpty()) {
            (contents.complete() ? warnings : problems).add(contents.complete() ? MISSING_CHECKSUM : CUT_END);
        }
        return new ZipVerification(Optional.of(contents.manifest()), problems, warnings);
    }

    /** Fills an empty folder that the caller deletes when this throws. */
    public BackupManifest materialize(Path archivePath, Path stagingDirectory) throws IOException {
        ManagedZipArchive archive = ManagedZipArchive.resolve(root, archivePath);
        Path staging = stagingDirectory.toAbsolutePath().normalize();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(staging)) {
            if (entries.iterator().hasNext()) {
                throw new ZipBackupException("The folder to restore into must be empty: " + staging);
            }
        }
        Contents contents = ZipArchiveReader.read(archive.archive(), new StagingTarget(staging), NO_PROGRESS);
        List<String> problems = problems(archive, contents, ZipFolder.readChecksum(archive.checksum()));
        if (!problems.isEmpty()) {
            throw new ZipArchiveDamagedException(problems.getFirst());
        }
        return contents.manifest();
    }

    private static List<String> problems(ManagedZipArchive archive, Contents contents, Optional<String> recorded) {
        List<String> problems = new ArrayList<>();
        if (!archive.names(contents.manifest())) {
            problems.add("The ZIP file " + archive.name() + " holds a different backup than its name says.");
        }
        if (recorded.isPresent() && !recorded.get().equals(contents.archiveSha256())) {
            problems.add("The ZIP backup does not match its checksum file (.sha256), so it changed after it was made.");
        }
        return problems;
    }

    /** False when the archive was already gone. Never creates a missing folder: its drive may be away. */
    public boolean delete(Path archivePath) throws IOException {
        ManagedZipArchive archive = ManagedZipArchive.resolve(root, archivePath);
        if (!Files.isDirectory(archive.folder())) {
            if (removedByHand(archive.folder())) {
                return false;
            }
            if (rootOrigin == FolderOrigin.DEFAULT && Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) {
                // The delete screen shows 160 characters, so what to do comes before the path.
                throw new ZipBackupException("The ZIP folder does not exist. Move your old one there, or make an"
                        + " empty one if you deleted the backups: " + root);
            }
            throw new ZipBackupException("The ZIP folder " + archive.folder() + " cannot be reached, so nothing"
                    + " was deleted. Check that its drive is connected and try again.");
        }
        try {
            return new ZipFolder(archive.folder()).locked(() -> deleteLocked(archive));
        } catch (IOException exception) {
            throw new ZipBackupException("The ZIP backup " + archive.name() + " could not be deleted ("
                    + ZipBackupException.reason(exception) + "). Check that the ZIP folder is not read-only"
                    + " and that no other program has the file open.", exception);
        }
    }

    /** A default folder that does not exist proves nothing: after lost settings, the backups are in another folder. */
    private boolean removedByHand(Path worldFolder) {
        return rootOrigin == FolderOrigin.DEFAULT && Files.isDirectory(root)
                && Files.notExists(worldFolder, LinkOption.NOFOLLOW_LINKS);
    }

    /** The archive goes first, so a failure leaves the backup whole. */
    private static boolean deleteLocked(ManagedZipArchive archive) throws IOException {
        boolean deleted = ZipFolder.deleteIfExists(archive.archive());
        try {
            ZipFolder.deleteIfExists(archive.checksum());
        } catch (IOException exception) {
            if (!deleted) {
                throw exception;
            }
            LOGGER.warn("Deleted {} but not its checksum file: {}", archive.archive(), exception.toString());
        }
        return deleted;
    }

    /** Copies the file the preview saw; the same file already stored counts as imported, a different one is refused. */
    public ZipBackupArtifact importCopy(ZipImportCandidate candidate) throws IOException {
        ManagedZipArchive archive = ManagedZipArchive.of(root, candidate.manifest());
        ZipFolder folder = openFolder(archive);
        return folder.locked(() -> {
            folder.sweep();
            if (!Files.exists(archive.archive(), LinkOption.NOFOLLOW_LINKS)) {
                copyAndPublish(candidate, archive);
            } else if (!Digests.sha256(archive.archive()).equals(candidate.archiveSha256())) {
                throw new ZipBackupException("The ZIP folder already holds a different file for this backup, "
                        + archive.name() + ". Delete that backup first to import this one.");
            }
            return new ZipBackupArtifact(candidate.manifest(), archive.archive());
        });
    }

    private static void copyAndPublish(ZipImportCandidate candidate, ManagedZipArchive archive) throws IOException {
        try {
            copy(candidate.archivePath(), archive.partial());
            Contents contents = ZipArchiveReader.read(archive.partial(), Target.NONE, NO_PROGRESS);
            if (!contents.archiveSha256().equals(candidate.archiveSha256())
                    || !contents.manifest().equals(candidate.manifest())) {
                throw new ZipBackupException("The ZIP file " + candidate.archivePath().getFileName()
                        + " changed after the import preview. Preview the folder again.");
            }
            ZipFolder.publish(archive, contents.archiveSha256());
        } catch (IOException | RuntimeException failure) {
            ZipFolder.deleteAfterFailure(failure, archive.partial());
            throw failure;
        }
    }

    private static void copy(Path source, Path target) throws IOException {
        try (FileChannel input = FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                FileChannel output = FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            long size = input.size();
            long copied = 0;
            while (copied < size) {
                long count = input.transferTo(copied, size - copied, output);
                if (count == 0) {
                    throw new IOException("The ZIP file " + source.getFileName() + " became shorter while it was copied");
                }
                copied += count;
            }
            output.force(true);
        }
    }

    private ZipFolder openFolder(ManagedZipArchive archive) throws ZipBackupException {
        try {
            if (rootOrigin == FolderOrigin.DEFAULT) {
                Files.createDirectories(archive.folder());
            } else if (!Files.isDirectory(archive.folder())) {
                Files.createDirectory(archive.folder());
            }
        } catch (NoSuchFileException missingRoot) {
            throw new ZipBackupException("The ZIP folder " + root + " cannot be reached. Check that its drive is"
                    + " connected, or choose another ZIP folder.", missingRoot);
        } catch (IOException exception) {
            throw new ZipBackupException("The ZIP folder " + root + " cannot be created or reached ("
                    + ZipBackupException.reason(exception) + "). Check that its drive is connected,"
                    + " or choose another ZIP folder.", exception);
        }
        return new ZipFolder(archive.folder());
    }

    private List<Path> worldFolders() throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        return list(root, entry -> isWorldId(entry.getFileName().toString()) && Files.isDirectory(entry));
    }

    private static List<Path> archiveFiles(Path folder) throws IOException {
        return list(folder, entry -> ManagedZipArchive.backupId(entry.getFileName().toString()).isPresent()
                && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS));
    }

    private static List<Path> list(Path folder, DirectoryStream.Filter<Path> filter) throws IOException {
        List<Path> found = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder, filter)) {
            entries.forEach(found::add);
        }
        found.sort(null);
        return found;
    }

    /** Empty, and logged, when the archive cannot be read, is damaged, or names another backup. */
    public Optional<ZipBackupArtifact> readArchive(Path file) throws IOException {
        ManagedZipArchive archive = ManagedZipArchive.resolve(root, file);
        String problem;
        try {
            BackupManifest manifest = ZipArchiveReader.readManifest(file);
            if (archive.names(manifest)) {
                return Optional.of(new ZipBackupArtifact(manifest, file));
            }
            problem = "it holds a different backup than its name says";
        } catch (IOException failure) {
            if (Thread.currentThread().isInterrupted()) {
                throw failure;
            }
            problem = failure instanceof ZipBackupException
                    ? failure.getMessage()
                    : "it cannot be read (" + ZipBackupException.reason(failure) + ")";
        }
        LOGGER.warn("Left out the ZIP backup {}: {}", file, problem);
        return Optional.empty();
    }

    private static boolean isWorldId(String name) {
        try {
            WorldId.parse(name);
            return true;
        } catch (IllegalArgumentException notAWorld) {
            return false;
        }
    }

    private record StagingTarget(Path staging) implements Target {
        @Override
        public void start(BackupManifest manifest) throws IOException {
            long usable = Files.getFileStore(staging).getUsableSpace();
            // Network shares and some virtual file systems report zero when they cannot tell.
            if (usable > 0 && manifest.sourceByteCount() > usable) {
                throw new ZipBackupException(String.format(Locale.ROOT,
                        "There is not enough free space to restore this backup: it needs %,.1f MB and"
                                + " the drive has %,.1f MB free. Free some space and try again.",
                        manifest.sourceByteCount() / 1e6, usable / 1e6));
            }
        }

        @Override
        public void folder(String path) throws IOException {
            Files.createDirectories(PortablePath.resolveInside(staging, path));
        }

        @Override
        public OutputStream file(String path) throws IOException {
            Path target = PortablePath.resolveInside(staging, path);
            Files.createDirectories(target.getParent());
            return Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        }
    }
}
