package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.storage.zip.ZipArchiveReader.Contents;
import dev.ishaanko.worldarchive.storage.zip.ZipArchiveReader.Target;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/** Finds backups among the ZIP files below a folder and checks each in full, so whatever it offers will import. */
public final class ZipImportScanner {
    private static final int MAXIMUM_ISSUE_LENGTH = 512;

    private final List<ZipImportCandidate> found = new ArrayList<>();
    private final List<ZipImportIssue> issues = new ArrayList<>();

    public ZipImportScan scan(Path selectedRoot) throws IOException {
        Path root = selectedRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new ZipBackupException("The folder " + root + " does not exist or cannot be opened.");
        }
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                String name = file.getFileName().toString();
                // On exFAT and network drives, macOS keeps extra data about "a.zip" in a file named "._a.zip".
                if (attributes.isRegularFile() && name.toLowerCase(Locale.ROOT).endsWith(".zip")
                        && !name.startsWith("._")) {
                    inspect(file);
                }
                requireNotInterrupted();
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exception) {
                reject(file, "This file or folder cannot be read");
                return FileVisitResult.CONTINUE;
            }
        });
        List<ZipImportCandidate> candidates = withoutCopies();
        issues.sort(Comparator.comparing(issue -> issue.path().toString()));
        return new ZipImportScan(candidates, issues);
    }

    private void inspect(Path file) {
        try {
            // Refuses another program's ZIP file after its first entry instead of reading all of it.
            ZipArchiveReader.readManifest(file);
            Contents contents = ZipArchiveReader.read(file, Target.NONE, _ -> { });
            Optional<String> recorded = ZipFolder.readChecksum(
                    file.resolveSibling(file.getFileName() + ManagedZipArchive.CHECKSUM_SUFFIX));
            if (recorded.isPresent() && !recorded.get().equals(contents.archiveSha256())) {
                reject(file, "The ZIP backup does not match its checksum file (.sha256), so it changed after it was made");
            } else if (recorded.isEmpty() && !contents.complete()) {
                reject(file, "The end of this ZIP backup is missing or cut short, and it has no checksum"
                        + " file (.sha256), so other ZIP programs cannot open it");
            } else {
                found.add(new ZipImportCandidate(contents.manifest(), file, contents.archiveSha256()));
            }
        } catch (ZipArchiveDamagedException damaged) {
            reject(file, damaged.getMessage());
        } catch (IOException exception) {
            reject(file, "This file cannot be read (" + ZipBackupException.reason(exception) + ")");
        }
    }

    /** Identical copies of a backup count once; different files that claim one backup are all refused. */
    private List<ZipImportCandidate> withoutCopies() {
        List<ZipImportCandidate> kept = new ArrayList<>();
        found.stream().collect(Collectors.groupingBy(candidate -> candidate.manifest().backupId())).values().forEach(copies -> {
            if (copies.stream().map(ZipImportCandidate::archiveSha256).distinct().count() == 1) {
                kept.add(copies.stream().min(Comparator.comparing(copy -> copy.archivePath().toString())).orElseThrow());
            } else {
                copies.forEach(copy -> reject(copy.archivePath(),
                        "Other ZIP files claim to be the same backup but hold different data"));
            }
        });
        kept.sort(Comparator.comparing((ZipImportCandidate candidate) -> candidate.manifest().createdAt())
                .thenComparing(candidate -> candidate.manifest().backupId()));
        return kept;
    }

    private void reject(Path file, String message) {
        issues.add(new ZipImportIssue(file, SafeText.clean(message, MAXIMUM_ISSUE_LENGTH)));
    }

    private static void requireNotInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("The ZIP import scan was interrupted");
        }
    }
}
