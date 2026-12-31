package dev.ishaanko.worldarchive.support;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.text.Normalizer;
import java.util.EnumSet;
import java.util.List;
import java.util.stream.Stream;

public final class FileSystemSafety {
    private static final int READ_ATTEMPTS = 5;
    private static final long READ_RETRY_MILLIS = 50;

    private FileSystemSafety() {
    }

    /** Pass attributes read with NOFOLLOW_LINKS; a Windows junction reports isDirectory() and isOther(). */
    public static boolean isOrdinaryDirectory(BasicFileAttributes attributes) {
        return attributes.isDirectory() && !attributes.isOther();
    }

    /**
     * On exFAT, macOS lists and opens a name with accents in either Unicode form, but deletes it only by the form that
     * it was made with. For the other form, it says that the file is missing.
     */
    public static boolean deleteIfExists(Path path) throws IOException {
        if (Files.deleteIfExists(path)) {
            return true;
        }
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            for (Normalizer.Form form : List.of(Normalizer.Form.NFC, Normalizer.Form.NFD)) {
                Path made = path.resolveSibling(Normalizer.normalize(path.getFileName().toString(), form));
                if (Files.exists(made, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(path, made)
                        && Files.deleteIfExists(made)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Removes a link or junction itself, never its target. A missing tree is already deleted. */
    public static void deleteTree(Path tree) throws IOException {
        Files.walkFileTree(tree, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                    throws IOException {
                if (!isOrdinaryDirectory(attributes)) {
                    delete(tree, directory);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                delete(tree, file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                if (failure instanceof NoSuchFileException) {
                    return FileVisitResult.CONTINUE;
                }
                throw failure;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                delete(tree, directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public static void deleteContents(Path folder) throws IOException {
        try (Stream<Path> children = Files.list(folder)) {
            for (Path child : children.toList()) {
                deleteTree(child);
            }
        }
    }

    /** Takes no lock, so files and folders may disappear under it. One that cannot be read fails it: it is never left out. */
    public static long treeBytes(Path tree) throws IOException {
        try {
            if (!Files.readAttributes(tree, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory()) {
                throw new IOException(tree + " is not a folder");
            }
        } catch (NoSuchFileException missing) {
            return 0;
        }
        return bytesUnder(tree, tree, READ_ATTEMPTS);
    }

    private static long bytesUnder(Path tree, Path part, int attempts) throws IOException {
        long[] total = {0};
        Files.walkFileTree(part, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (attributes.isSymbolicLink()) {
                    throw new IOException("The folder " + tree + " contains a link: " + file);
                }
                total[0] = Math.addExact(total[0], attributes.isRegularFile() ? attributes.size() : 0);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                if (failure instanceof NoSuchFileException && Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS)) {
                    return FileVisitResult.CONTINUE;
                }
                // For a moment Windows also denies access to a folder that is being deleted.
                if (failure instanceof AccessDeniedException && attempts > 1) {
                    pauseBeforeRetry(failure);
                    total[0] = Math.addExact(total[0], bytesUnder(tree, file, attempts - 1));
                    return FileVisitResult.CONTINUE;
                }
                throw failure;
            }
        });
        return total[0];
    }

    private static void pauseBeforeRetry(IOException failure) throws IOException {
        try {
            Thread.sleep(READ_RETRY_MILLIS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failure;
        }
    }

    // Git's objects are read-only files, which Windows does not delete, and so are captures of WorldArchive 0.3.9.
    private static void delete(Path tree, Path path) throws IOException {
        try {
            deleteIfExists(path);
        } catch (AccessDeniedException exception) {
            if (!path.equals(tree)) {
                makeWritable(path.getParent());
            }
            makeWritable(path);
            deleteIfExists(path);
        }
    }

    private static void makeWritable(Path path) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(
                path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            posix.setPermissions(EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE));
            return;
        }
        DosFileAttributeView dos = Files.getFileAttributeView(
                path, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (dos != null) {
            dos.setReadOnly(false);
        }
    }
}
