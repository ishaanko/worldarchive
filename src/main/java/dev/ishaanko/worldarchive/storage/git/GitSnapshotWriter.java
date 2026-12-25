package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.core.BackupCapture;
import dev.ishaanko.worldarchive.core.WorldInventory;
import dev.ishaanko.worldarchive.support.Digests;
import dev.ishaanko.worldarchive.support.ParallelWork;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.Function;

/**
 * Writes the commit for one capture without publishing it. A file that matches the LFS patterns becomes an LFS object;
 * a region file that parses becomes an LFS object per bucket and an index under {@code .worldarchive/regions/}.
 */
final class GitSnapshotWriter {
    private static final int BUFFER_BYTES = 64 * 1_024;
    /** Eight with all their buckets keep the disk busy; on few processors that many would slow the game down. */
    private static final int REGIONS_AT_ONCE = Math.min(8, 2 * ParallelWork.CPU_WORKERS);
    /** Whole files can be large, and copying and hashing them is work for the processors, not for the disk alone. */
    private static final int WHOLE_FILES_AT_ONCE = 16;
    private final GitRepository repository;
    private final GitLfsObjects lfs;

    GitSnapshotWriter(GitRepository repository, GitLfsObjects lfs) {
        this.repository = repository;
        this.lfs = lfs;
    }

    /** The new commit and the private ref that keeps it until it is published. */
    record Written(String commitId, String privateRef) {
    }

    /** @param previous the bucketed regions of the world's newest snapshot, which unchanged region files reuse */
    Written write(BackupCapture capture, List<String> lfsPatterns, Map<String, GitRegionFile> previous)
            throws IOException, InterruptedException, GitStorageException {
        Set<String> lfsPaths = lfsPaths(capture);
        Map<String, GitRegionFile> regions = lfs.placing(() -> storeLfsFiles(capture, lfsPaths, previous));
        GitSnapshotManifest manifest = GitSnapshotManifest.create(regions.isEmpty()
                ? GitSnapshotManifest.WHOLE_FILES_VERSION
                : GitSnapshotManifest.REGION_BUCKETS_VERSION, capture.manifest(), lfsPatterns);
        return commit(manifest, output -> {
            for (WorldInventory.Entry file : capture.inventory().files()) {
                GitRegionFile region = regions.get(file.path());
                if (region != null) {
                    regionEntries(output, region);
                    continue;
                }
                text(output, "M 100644 inline " + file.path() + "\n");
                if (lfsPaths.contains(file.path())) {
                    data(output, new GitLfsPointer(file.sha256(), file.size()).text());
                } else {
                    copy(captured(capture, file), file, output);
                }
            }
        });
    }

    /** @return the region files that parse; each other file is one object */
    private Map<String, GitRegionFile> storeLfsFiles(BackupCapture capture, Set<String> lfsPaths,
            Map<String, GitRegionFile> previous) throws IOException, InterruptedException, GitStorageException {
        Map<String, GitRegionFile> regions = bucketed(capture.inventory().files().stream()
                .filter(file -> lfsPaths.contains(file.path()) && Region.isRegionFile(file.path()))
                .toList(), file -> captured(capture, file), previous);
        List<WorldInventory.Entry> whole = capture.inventory().files().stream()
                .filter(file -> lfsPaths.contains(file.path()) && !regions.containsKey(file.path()))
                .toList();
        ParallelWork.forEach(whole, WHOLE_FILES_AT_ONCE,
                file -> lfs.store(captured(capture, file), file.path(), new GitLfsPointer(file.sha256(), file.size())));
        return regions;
    }

    /**
     * Writes the bucket format of an older snapshot: the same tree with each region file that parses replaced.
     *
     * @return empty when no region file parses, so there is nothing to convert
     */
    Optional<Written> convert(String oldCommit, GitSnapshotManifest old, Map<String, GitLfsPointer> regionFiles,
            Map<String, GitRegionFile> previous) throws IOException, InterruptedException, GitStorageException {
        List<WorldInventory.Entry> files = regionFiles.entrySet().stream()
                .map(file -> new WorldInventory.Entry(file.getKey(), file.getValue().size(), file.getValue().sha256()))
                .toList();
        Map<String, GitRegionFile> regions =
                lfs.placing(() -> bucketed(files, file -> lfs.path(file.sha256()), previous));
        if (regions.isEmpty()) {
            return Optional.empty();
        }
        GitSnapshotManifest manifest = GitSnapshotManifest.create(
                GitSnapshotManifest.REGION_BUCKETS_VERSION, old.manifest(), old.lfsPatterns());
        String tree = GitRepository.objectId(repository.git("rev-parse", "--verify", oldCommit + "^{tree}"));
        return Optional.of(commit(manifest, output -> {
            text(output, "M 040000 " + tree + " \"\"\n");
            for (GitRegionFile region : regions.values()) {
                text(output, "D " + region.path() + "\n");
                regionEntries(output, region);
            }
        }));
    }

    /** The files that parse, in path order so that the tree does not depend on which worker finished first. */
    private SortedMap<String, GitRegionFile> bucketed(List<WorldInventory.Entry> files,
            Function<WorldInventory.Entry, Path> source, Map<String, GitRegionFile> previous)
            throws IOException, InterruptedException, GitStorageException {
        SortedMap<String, GitRegionFile> regions = new ConcurrentSkipListMap<>();
        ParallelWork.<WorldInventory.Entry, GitStorageException>forEach(files, REGIONS_AT_ONCE, file -> {
            GitRegionFile before = previous.get(file.path());
            if (before != null && before.isOf(file) && hasBuckets(before)) {
                regions.put(file.path(), before);
            } else {
                region(source.apply(file), file).ifPresent(region -> regions.put(file.path(), region));
            }
        });
        return regions;
    }

    private boolean hasBuckets(GitRegionFile region) throws IOException {
        for (GitLfsPointer bucket : region.buckets().values()) {
            if (!lfs.hasSize(bucket)) {
                return false;
            }
        }
        return true;
    }

    /** Works only on bytes that match the inventory, and proves that every bucket gives its chunks back. */
    private Optional<GitRegionFile> region(Path source, WorldInventory.Entry file)
            throws IOException, InterruptedException, GitStorageException {
        if (file.size() > Region.MAXIMUM_FILE_BYTES) {
            return Optional.empty();
        }
        // The file, its buckets and the file that a restore will write.
        try (var _ = Region.reserve(3 * file.size()); Arena arena = Arena.ofShared()) {
            ByteBuffer bytes = GitLfsObjects.read(source, file.size(), arena)
                    .filter(read -> Digests.sha256(read).equals(file.sha256()))
                    .orElseThrow(() -> changed(file));
            Optional<Region> parsed = Region.parse(bytes);
            if (parsed.isEmpty()) {
                return Optional.empty();
            }
            Region region = parsed.get();
            SortedMap<Integer, GitLfsPointer> buckets = new ConcurrentSkipListMap<>();
            ParallelWork.<Integer, GitStorageException>forEach(region.bucketNumbers(), Region.BUCKETS,
                    number -> buckets.put(number, storeBucket(region, number, file)));
            ByteBuffer stored = region.compacted(arena);
            RegionIndex index = new RegionIndex(
                    file.sha256(), file.size(), Digests.sha256(stored), stored.remaining());
            return Optional.of(new GitRegionFile(file.path(), index, buckets));
        }
    }

    private GitLfsPointer storeBucket(Region region, int number, WorldInventory.Entry file)
            throws IOException, InterruptedException, GitStorageException {
        try (Arena arena = Arena.ofConfined()) {
            ByteBuffer bucket = region.encode(number, arena);
            if (!Region.decode(number, bucket).equals(region.chunksOf(number))) {
                throw new GitStorageException("The region file " + file.path()
                        + " cannot be stored in parts. Try the backup again.");
            }
            GitLfsPointer pointer = new GitLfsPointer(Digests.sha256(bucket), bucket.remaining());
            lfs.store(bucket, pointer);
            return pointer;
        }
    }

    /** What Git's own attributes send to LFS, and any file that a reader would mistake for a pointer. */
    private Set<String> lfsPaths(BackupCapture capture) throws IOException, InterruptedException, GitStorageException {
        WorldInventory inventory = capture.inventory();
        StringBuilder request = new StringBuilder();
        inventory.files().stream()
                .filter(file -> file.size() > 0)
                .forEach(file -> request.append(file.path()).append('\0'));
        Set<String> lfsPaths = new HashSet<>();
        if (request.isEmpty()) {
            return lfsPaths;
        }
        repository.stream(GitCommand.Input.utf8(request.toString()), output -> {
            for (String[] answer = next(output); answer != null; answer = next(output)) {
                if (answer[2].equals("lfs")) {
                    lfsPaths.add(answer[0]);
                }
            }
        }, "check-attr", "-z", "--stdin", "filter");
        for (WorldInventory.Entry file : inventory.files()) {
            if (!lfsPaths.contains(file.path()) && readsAsPointer(capture, file)) {
                lfsPaths.add(file.path());
            }
        }
        return lfsPaths;
    }

    /** True for a file of a datapack that was cloned without Git LFS. */
    private static boolean readsAsPointer(BackupCapture capture, WorldInventory.Entry file) throws IOException {
        if (file.size() >= GitLfsPointer.MAXIMUM_BYTES || file.size() < GitLfsPointer.HEADER_LENGTH) {
            return false;
        }
        try (InputStream input = Files.newInputStream(captured(capture, file), LinkOption.NOFOLLOW_LINKS)) {
            return GitLfsPointer.startsWithHeader(input.readNBytes(GitLfsPointer.HEADER_LENGTH));
        }
    }

    /** One {@code <path> NUL <attribute> NUL <value> NUL} answer of {@code check-attr -z}, or null at the end. */
    private static String[] next(InputStream output) throws IOException, GitStorageException {
        String[] answer = new String[3];
        for (int field = 0; field < answer.length; field++) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int next;
            while ((next = output.read()) > 0) {
                bytes.write(next);
            }
            if (next < 0) {
                if (field == 0 && bytes.size() == 0) {
                    return null;
                }
                throw new GitStorageException("Git returned incomplete attributes");
            }
            answer[field] = bytes.toString(StandardCharsets.UTF_8);
        }
        return answer;
    }

    @FunctionalInterface
    private interface Tree {
        void writeTo(OutputStream output) throws IOException;
    }

    private Written commit(GitSnapshotManifest manifest, Tree tree)
            throws IOException, InterruptedException, GitStorageException {
        String privateRef = "refs/worldarchive/staging/" + UUID.randomUUID();
        long time = manifest.manifest().createdAt().getEpochSecond();
        String commit = GitRepository.objectId(repository.git(pipe -> {
            OutputStream output = new BufferedOutputStream(pipe, BUFFER_BYTES);
            text(output, "commit " + privateRef + "\nmark :1\n"
                    + "author WorldArchive <worldarchive@localhost> " + time + " +0000\n"
                    + "committer WorldArchive <worldarchive@localhost> " + time + " +0000\n");
            data(output, manifest.commitMessage());
            tree.writeTo(output);
            text(output, "M 100644 inline " + GitTreeValidator.MANIFEST_PATH + "\n");
            data(output, GitSnapshotManifestCodec.encode(manifest));
            text(output, "\nget-mark :1\ndone\n");
            output.flush();
        }, "fast-import", "--quiet", "--done"));
        return new Written(commit, privateRef);
    }

    private static void regionEntries(OutputStream output, GitRegionFile region) throws IOException {
        text(output, "M 100644 inline " + region.indexPath() + "\n");
        data(output, region.index().encode());
        for (Map.Entry<Integer, GitLfsPointer> bucket : region.buckets().entrySet()) {
            text(output, "M 100644 inline " + region.bucketPath(bucket.getKey()) + "\n");
            data(output, bucket.getValue().text());
        }
    }

    private static void copy(Path source, WorldInventory.Entry file, OutputStream output) throws IOException {
        text(output, "data " + file.size() + "\n");
        MessageDigest digest = Digests.sha256();
        byte[] buffer = new byte[BUFFER_BYTES];
        long remaining = file.size();
        try (InputStream input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
            for (int read; (read = input.read(buffer)) >= 0; remaining -= read) {
                if (read > remaining) {
                    throw changed(file);
                }
                digest.update(buffer, 0, read);
                output.write(buffer, 0, read);
            }
        }
        if (remaining != 0 || !Digests.hex(digest.digest()).equals(file.sha256())) {
            throw changed(file);
        }
        text(output, "\n");
    }

    private static IOException changed(WorldInventory.Entry file) {
        return new IOException("The captured file " + file.path() + " changed. Try the backup again.");
    }

    private static void data(OutputStream output, String text) throws IOException {
        data(output, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void data(OutputStream output, byte[] bytes) throws IOException {
        text(output, "data " + bytes.length + "\n");
        output.write(bytes);
        text(output, "\n");
    }

    private static void text(OutputStream output, String text) throws IOException {
        output.write(text.getBytes(StandardCharsets.UTF_8));
    }

    private static Path captured(BackupCapture capture, WorldInventory.Entry file) {
        return PortablePath.resolveInside(capture.worldDirectory(), file.path());
    }
}
