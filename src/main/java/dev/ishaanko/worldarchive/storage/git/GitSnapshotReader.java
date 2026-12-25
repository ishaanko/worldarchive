package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.core.WorldInventory;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.support.Digests;
import dev.ishaanko.worldarchive.support.ParallelWork;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Reads snapshots back and proves them against their manifest. Only what a snapshot names is read, so a damaged object
 * that no snapshot uses never fails a backup.
 */
final class GitSnapshotReader {
    private static final int MAXIMUM_MANIFEST_BYTES = 1_024 * 1_024;
    private static final int MAXIMUM_COMMIT_BYTES = 64 * 1_024;
    private final GitRepository repository;
    private final GitLfsObjects lfs;

    GitSnapshotReader(GitRepository repository, GitLfsObjects lfs) {
        this.repository = repository;
        this.lfs = lfs;
    }

    /** Whether each Git LFS object must exist with its size, or must also hold the bytes its name promises. */
    enum LfsCheck {
        SIZE, CONTENT
    }

    record Contents(
            GitSnapshotManifest manifest,
            WorldInventory inventory,
            Map<String, GitLfsPointer> lfsFiles,
            List<GitRegionFile> regions) {
        Set<GitLfsPointer> lfsObjects() {
            return Stream.concat(lfsFiles.values().stream(),
                            regions.stream().flatMap(region -> region.buckets().values().stream()))
                    .collect(Collectors.toSet());
        }
    }

    /** Leaves the Git LFS objects themselves unchecked. */
    Contents read(GitSnapshot snapshot) throws IOException, InterruptedException, GitStorageException {
        return read(snapshot, Optional.empty());
    }

    Contents verify(GitSnapshot snapshot, LfsCheck check)
            throws IOException, InterruptedException, GitStorageException {
        Contents contents = read(snapshot, Optional.empty());
        if (check == LfsCheck.SIZE) {
            for (GitLfsPointer pointer : contents.lfsFiles().values()) {
                lfs.requireSize(pointer);
            }
            for (GitRegionFile region : contents.regions()) {
                requireBucketSizes(region);
            }
            return contents;
        }
        prove(contents.lfsFiles().values(), contents.regions());
        return contents;
    }

    /**
     * Checks a snapshot as {@link LfsCheck#CONTENT} does, except for the bytes it shares with {@code proven}. Only for
     * one that passed under the same lock with no failure since: a failure may have set a shared object aside.
     */
    Contents verifyAfter(Contents proven, GitSnapshot snapshot)
            throws IOException, InterruptedException, GitStorageException {
        Contents contents = read(snapshot, Optional.empty());
        Set<GitLfsPointer> files = new HashSet<>(contents.lfsFiles().values());
        files.removeAll(new HashSet<>(proven.lfsFiles().values()));
        Set<GitRegionFile> regions = new HashSet<>(contents.regions());
        regions.removeAll(new HashSet<>(proven.regions()));
        prove(files, regions);
        return contents;
    }

    private void prove(Collection<GitLfsPointer> files, Collection<GitRegionFile> regions)
            throws IOException, InterruptedException, GitStorageException {
        ParallelWork.<GitLfsPointer, GitStorageException>forEach(files, ParallelWork.CPU_WORKERS,
                pointer -> lfs.copyTo(pointer, OutputStream.nullOutputStream()));
        ParallelWork.<GitRegionFile, GitStorageException>forEach(regions, ParallelWork.CPU_WORKERS,
                region -> rebuild(region, file -> { }));
    }

    /** Requires every file to equal the captured one. The writer has already proven the LFS objects it made. */
    Contents verifyWritten(GitSnapshot snapshot, WorldInventory captured)
            throws IOException, InterruptedException, GitStorageException {
        Contents contents = read(snapshot, Optional.empty());
        if (!contents.inventory().equals(captured)) {
            Set<WorldInventory.Entry> expected = new HashSet<>(captured.files());
            String differing = Stream.concat(
                            contents.inventory().files().stream().filter(file -> !expected.remove(file)),
                            expected.stream())
                    .map(WorldInventory.Entry::path)
                    .findFirst()
                    .orElse("a file");
            throw new GitStorageException("Git stored " + differing + " differently from the captured world. Try the backup again.");
        }
        return contents;
    }

    /** Writes into an empty staging folder, and nothing before the snapshot matches the expected manifest. */
    Contents restore(GitSnapshot snapshot, BackupManifest expected, Path staging)
            throws IOException, InterruptedException, GitStorageException {
        Contents contents = read(snapshot, Optional.of(new Restore(expected, staging)));
        ParallelWork.<Map.Entry<String, GitLfsPointer>, GitStorageException>forEach(
                contents.lfsFiles().entrySet(), ParallelWork.CPU_WORKERS, file -> {
                    try (OutputStream target = create(staging, file.getKey())) {
                        lfs.copyTo(file.getValue(), target);
                    }
                });
        ParallelWork.<GitRegionFile, GitStorageException>forEach(contents.regions(), ParallelWork.CPU_WORKERS,
                region -> rebuild(region, file -> {
                    try (FileChannel target = FileChannel.open(createParents(staging, region.path()),
                            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                        while (file.hasRemaining()) {
                            target.write(file);
                        }
                    }
                }));
        return contents;
    }

    /** What the next backup may reuse; nothing when the regions cannot be read, and then it writes them all again. */
    Map<String, GitRegionFile> reusableRegions(GitSnapshot snapshot) throws IOException, InterruptedException {
        try {
            List<GitTreeValidator.Listing> listing = new ArrayList<>(1);
            repository.stream(GitCommand.Input.NONE, output -> listing.add(GitTreeValidator.read(output)),
                    "ls-tree", "-r", "-z", "--full-tree", snapshot.commitId(), "--", GitRegionFile.TREE_FOLDER);
            List<GitTreeValidator.RegionParts> parts = listing.getFirst().regions();
            Map<String, GitRegionFile> regions = new HashMap<>();
            if (parts.isEmpty()) {
                return regions;
            }
            StringBuilder request = new StringBuilder();
            parts.forEach(region -> appendRequest(request, region));
            repository.stream(GitCommand.Input.utf8(request.toString()), output -> {
                GitObjectStream objects = new GitObjectStream(output);
                for (GitTreeValidator.RegionParts region : parts) {
                    regions.put(region.path(), readRegion(region, objects));
                }
            }, "cat-file", "--batch");
            return regions;
        } catch (GitStorageException exception) {
            return Map.of();
        }
    }

    /** Leaves out a snapshot whose commit or manifest is missing or does not match; the caller counts it as a problem. */
    Map<BackupId, BackupManifest> manifests(Collection<GitSnapshot> snapshots)
            throws IOException, InterruptedException, GitStorageException {
        Map<String, BackupManifest> byCommit = manifestsByCommit(snapshots.stream().map(GitSnapshot::commitId).toList());
        Map<BackupId, BackupManifest> manifests = new LinkedHashMap<>();
        for (GitSnapshot snapshot : snapshots) {
            BackupManifest manifest = byCommit.get(snapshot.commitId());
            if (manifest != null && names(snapshot, manifest)) {
                manifests.put(snapshot.backupId(), manifest);
            }
        }
        return manifests;
    }

    /** Leaves out commits that WorldArchive did not write. */
    Map<String, BackupManifest> manifestsByCommit(List<String> commits)
            throws IOException, InterruptedException, GitStorageException {
        Map<String, BackupManifest> manifests = new LinkedHashMap<>();
        if (commits.isEmpty()) {
            return manifests;
        }
        StringBuilder request = new StringBuilder();
        for (String commit : commits) {
            request.append(commit).append('\n')
                    .append(commit).append(':').append(GitTreeValidator.MANIFEST_PATH).append('\n');
        }
        repository.stream(GitCommand.Input.utf8(request.toString()), output -> {
            GitObjectStream objects = new GitObjectStream(output);
            for (String commitId : commits) {
                Optional<Commit> commit = readCommit(objects, commitId);
                Optional<GitSnapshotManifest> manifest = readManifest(objects, commitId);
                if (commit.isPresent() && manifest.isPresent() && binds(commit.get(), manifest.get())) {
                    manifests.put(commitId, manifest.get().manifest());
                }
            }
        }, "cat-file", "--batch");
        return manifests;
    }

    /**
     * The LFS objects that any object in the repository points at, reachable or not. Compaction deletes all others, and
     * Git exits 0 for objects it cannot read, so this fails unless all that the kept commits hold was listed and read.
     */
    Set<String> referencedLfsObjects(Collection<String> keptCommits)
            throws IOException, InterruptedException, GitStorageException {
        Set<String> unlisted = new HashSet<>();
        repository.stream(GitCommand.Input.utf8(String.join("\n", keptCommits) + "\n"), output -> {
            BufferedReader lines = new BufferedReader(new InputStreamReader(output, StandardCharsets.UTF_8));
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                unlisted.add(line.split(" ", 2)[0]);
            }
        }, "rev-list", "--objects", "--stdin");
        List<String> smallBlobs = new ArrayList<>();
        repository.stream(GitCommand.Input.NONE, output -> {
            BufferedReader lines = new BufferedReader(new InputStreamReader(output, StandardCharsets.UTF_8));
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                String[] fields = line.split(" ");
                if (fields.length != 3) {
                    throw unreadable(fields[0]);
                }
                unlisted.remove(fields[0]);
                if (fields[1].equals("blob") && Long.parseLong(fields[2]) < GitLfsPointer.MAXIMUM_BYTES) {
                    smallBlobs.add(fields[0]);
                }
            }
        }, "cat-file", "--batch-all-objects", "--batch-check");
        if (!unlisted.isEmpty()) {
            throw unreadable(unlisted.iterator().next());
        }
        return pointers(smallBlobs).stream().map(GitLfsPointer::sha256).collect(Collectors.toSet());
    }

    /** The pointers among these blobs, each smaller than {@link GitLfsPointer#MAXIMUM_BYTES}. */
    Set<GitLfsPointer> pointers(List<String> smallBlobs) throws IOException, InterruptedException, GitStorageException {
        Set<GitLfsPointer> pointers = new HashSet<>();
        if (smallBlobs.isEmpty()) {
            return pointers;
        }
        repository.stream(GitCommand.Input.utf8(String.join("\n", smallBlobs) + "\n"), output -> {
            GitObjectStream objects = new GitObjectStream(output);
            for (String blob : smallBlobs) {
                GitObjectStream.Header header = objects.next(blob);
                if (header.missing()) {
                    throw unreadable(blob);
                }
                pointerOrEmpty(objects.bytes(header, GitLfsPointer.MAXIMUM_BYTES)).ifPresent(pointers::add);
            }
        }, "cat-file", "--batch");
        return pointers;
    }

    private static GitStorageException unreadable(String objectId) {
        return new GitStorageException("Git cannot read its object " + objectId + ", which a backup of this world may"
                + " need, so none of its large files were removed. Verify the world's backups to find a damaged one.");
    }

    private Contents read(GitSnapshot snapshot, Optional<Restore> restore)
            throws IOException, InterruptedException, GitStorageException {
        List<GitTreeValidator.Listing> listing = new ArrayList<>(1);
        repository.stream(GitCommand.Input.NONE, output -> listing.add(GitTreeValidator.read(output)),
                "ls-tree", "-r", "-z", "--full-tree", snapshot.commitId());
        List<GitTreeEntry> entries = new ArrayList<>(listing.getFirst().files());
        List<GitTreeValidator.RegionParts> regions = listing.getFirst().regions();
        GitTreeEntry manifestEntry = entries.stream()
                .filter(entry -> entry.path().equals(GitTreeValidator.MANIFEST_PATH))
                .findFirst()
                .orElseThrow(() -> new GitStorageException("The Git snapshot has no WorldArchive manifest"));
        entries.remove(manifestEntry);
        FileReader files = new FileReader(snapshot, entries, regions, restore);
        StringBuilder request = new StringBuilder(snapshot.commitId()).append('\n')
                .append(manifestEntry.objectId()).append('\n');
        entries.forEach(entry -> request.append(entry.objectId()).append('\n'));
        regions.forEach(region -> appendRequest(request, region));
        repository.stream(GitCommand.Input.utf8(request.toString()), files, "cat-file", "--batch");
        WorldInventory inventory = files.inventory();
        BackupManifest backup = files.manifest().manifest();
        if (inventory.fileCount() != backup.sourceFileCount()
                || inventory.byteCount() != backup.sourceByteCount()
                || !inventory.contentSha256().equals(backup.contentSha256())
                || !inventory.inventorySha256().equals(backup.inventorySha256())) {
            throw new GitStorageException("The files in the Git snapshot do not match its manifest");
        }
        return new Contents(files.manifest(), inventory, files.lfsFiles, files.regions);
    }

    private void requireBucketSizes(GitRegionFile region) throws IOException, GitStorageException {
        try {
            for (GitLfsPointer bucket : region.buckets().values()) {
                lfs.requireSize(bucket);
            }
        } catch (GitStorageException exception) {
            throw damaged(region.path(), exception);
        }
    }

    @FunctionalInterface
    private interface RegionTarget {
        void write(ByteBuffer file) throws IOException;
    }

    private void rebuild(GitRegionFile region, RegionTarget target)
            throws IOException, InterruptedException, GitStorageException {
        long buckets = region.buckets().values().stream().mapToLong(GitLfsPointer::size).sum();
        try (var _ = Region.reserve(buckets + region.index().storedSize()); Arena arena = Arena.ofConfined()) {
            List<Region.Chunk> chunks = new ArrayList<>();
            for (Map.Entry<Integer, GitLfsPointer> bucket : region.buckets().entrySet()) {
                if (bucket.getValue().size() > Region.MAXIMUM_BUCKET_BYTES) {
                    throw new GitStorageException("One of its buckets is larger than it can be; the snapshot is damaged");
                }
                chunks.addAll(Region.decode(bucket.getKey(), lfs.read(bucket.getValue(), arena)));
            }
            ByteBuffer file = Region.ofBuckets(chunks).compacted(arena);
            if (file.remaining() != region.index().storedSize()
                    || !Digests.sha256(file).equals(region.index().storedSha256())) {
                throw new GitStorageException(
                        "Its buckets do not rebuild the file the snapshot recorded; the snapshot is damaged");
            }
            target.write(file);
        } catch (GitStorageException exception) {
            throw damaged(region.path(), exception);
        }
    }

    private static GitStorageException damaged(String path, GitStorageException exception) {
        return new GitStorageException("The region file " + path + " of this backup cannot be restored. "
                + exception.getMessage(), exception);
    }

    private static void appendRequest(StringBuilder request, GitTreeValidator.RegionParts region) {
        request.append(region.index().objectId()).append('\n');
        region.buckets().values().forEach(bucket -> request.append(bucket.objectId()).append('\n'));
    }

    private static GitRegionFile readRegion(GitTreeValidator.RegionParts region, GitObjectStream objects)
            throws IOException, GitStorageException {
        try {
            RegionIndex index = RegionIndex.decode(smallBlob(objects, region.index().path()));
            SortedMap<Integer, GitLfsPointer> buckets = new TreeMap<>();
            for (Map.Entry<Integer, GitTreeEntry> bucket : region.buckets().entrySet()) {
                GitLfsPointer pointer = GitLfsPointer.parse(smallBlob(objects, bucket.getValue().path()))
                        .orElseThrow(() -> new GitStorageException("The snapshot stores " + bucket.getValue().path()
                                + " as something other than a Git LFS pointer; the snapshot is damaged"));
                buckets.put(bucket.getKey(), pointer);
            }
            return new GitRegionFile(region.path(), index, buckets);
        } catch (GitStorageException exception) {
            throw damaged(region.path(), exception);
        }
    }

    private static byte[] smallBlob(GitObjectStream objects, String path) throws IOException, GitStorageException {
        GitObjectStream.Header header = objects.next(path);
        if (header.missing() || !header.type().equals("blob")) {
            throw new GitStorageException("The Git snapshot is missing " + path);
        }
        if (header.size() >= GitLfsPointer.MAXIMUM_BYTES) {
            objects.skip(header);
            throw new GitStorageException("The snapshot holds " + path + " larger than it can be; the snapshot is damaged");
        }
        return objects.bytes(header, GitLfsPointer.MAXIMUM_BYTES);
    }

    private record Restore(BackupManifest expected, Path staging) {
    }

    private static boolean matches(GitSnapshot snapshot, Commit commit, GitSnapshotManifest manifest) {
        return names(snapshot, manifest.manifest()) && binds(commit, manifest);
    }

    private static boolean names(GitSnapshot snapshot, BackupManifest manifest) {
        return manifest.worldId().equals(snapshot.worldId()) && manifest.backupId().equals(snapshot.backupId());
    }

    /** A commit repeats its manifest's identity and time, so neither can be swapped alone. */
    private static boolean binds(Commit commit, GitSnapshotManifest manifest) {
        return commit.message().stripTrailing().equals(manifest.commitMessage().stripTrailing())
                && commit.committedAt().getEpochSecond() == manifest.manifest().createdAt().getEpochSecond();
    }

    private static Optional<Commit> readCommit(GitObjectStream objects, String commitId)
            throws IOException, GitStorageException {
        GitObjectStream.Header header = objects.next(commitId);
        if (header.missing()) {
            return Optional.empty();
        }
        if (!header.type().equals("commit") || header.size() > MAXIMUM_COMMIT_BYTES) {
            objects.skip(header);
            return Optional.empty();
        }
        return Commit.parse(objects.bytes(header, MAXIMUM_COMMIT_BYTES));
    }

    private static Optional<GitSnapshotManifest> readManifest(GitObjectStream objects, String commitId)
            throws IOException, GitStorageException {
        GitObjectStream.Header header = objects.next(commitId + ":" + GitTreeValidator.MANIFEST_PATH);
        if (header.missing()) {
            return Optional.empty();
        }
        if (!header.type().equals("blob") || header.size() > MAXIMUM_MANIFEST_BYTES) {
            objects.skip(header);
            return Optional.empty();
        }
        try {
            return Optional.of(GitSnapshotManifestCodec.decode(objects.bytes(header, MAXIMUM_MANIFEST_BYTES)));
        } catch (IOException exception) {
            return Optional.empty();
        }
    }

    private static Optional<GitLfsPointer> pointerOrEmpty(byte[] blob) {
        try {
            return GitLfsPointer.parse(blob);
        } catch (GitStorageException exception) {
            return Optional.empty();
        }
    }

    private static OutputStream create(Path staging, String path) throws IOException {
        return Files.newOutputStream(createParents(staging, path),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private static Path createParents(Path staging, String path) throws IOException {
        Path target = PortablePath.resolveInside(staging, path);
        Files.createDirectories(target.getParent());
        return target;
    }

    private record Commit(Instant committedAt, String message) {
        static Optional<Commit> parse(byte[] object) {
            String text = new String(object, StandardCharsets.UTF_8);
            int end = text.indexOf("\n\n");
            if (end < 0) {
                return Optional.empty();
            }
            for (String line : text.substring(0, end).split("\n")) {
                String[] fields = line.split(" ");
                if (fields[0].equals("committer") && fields.length >= 3) {
                    try {
                        long seconds = Long.parseLong(fields[fields.length - 2]);
                        return Optional.of(new Commit(Instant.ofEpochSecond(seconds), text.substring(end + 2)));
                    } catch (NumberFormatException exception) {
                        return Optional.empty();
                    }
                }
            }
            return Optional.empty();
        }
    }

    /** The commit and manifest come first and must match each other and the ref before any file is read. */
    private static final class FileReader implements GitCommandRunner.OutputReader {
        private final GitSnapshot snapshot;

        private final List<GitTreeEntry> entries;

        private final List<GitTreeValidator.RegionParts> regionParts;

        private final Optional<Restore> restore;

        private final List<WorldInventory.Entry> files = new ArrayList<>();

        private final Map<String, GitLfsPointer> lfsFiles = new HashMap<>();

        private final List<GitRegionFile> regions = new ArrayList<>();

        private GitSnapshotManifest manifest;

        FileReader(GitSnapshot snapshot, List<GitTreeEntry> entries, List<GitTreeValidator.RegionParts> regionParts,
                Optional<Restore> restore) {
            this.snapshot = snapshot;
            this.entries = entries;
            this.regionParts = regionParts;
            this.restore = restore;
        }

        @Override
        public void read(InputStream output) throws IOException, InterruptedException, GitStorageException {
            GitObjectStream objects = new GitObjectStream(output);
            Commit commit = readCommit(objects, snapshot.commitId())
                    .orElseThrow(() -> new GitStorageException("The Git snapshot's commit is missing or damaged"));
            GitObjectStream.Header header = objects.next(GitTreeValidator.MANIFEST_PATH);
            if (header.missing() || !header.type().equals("blob")) {
                throw new GitStorageException("The Git snapshot's manifest is missing");
            }
            manifest = decode(objects.bytes(header, MAXIMUM_MANIFEST_BYTES));
            if (!matches(snapshot, commit, manifest)) {
                throw new GitStorageException("The Git snapshot's commit does not match its manifest");
            }
            if (restore.filter(target -> !target.expected().equals(manifest.manifest())).isPresent()) {
                throw new GitStorageException("The Git snapshot does not match the backup in the catalog");
            }
            if (!regionParts.isEmpty() && manifest.storageFormatVersion() != GitSnapshotManifest.REGION_BUCKETS_VERSION) {
                throw new GitStorageException("The Git snapshot holds region buckets, which its storage format does not"
                        + " allow; the snapshot is damaged");
            }
            for (GitTreeEntry entry : entries) {
                if (Thread.interrupted()) {
                    throw new InterruptedException("Reading a Git snapshot was cancelled");
                }
                GitObjectStream.Header file = objects.next(entry.path());
                if (file.missing() || !file.type().equals("blob")) {
                    throw new GitStorageException("The Git snapshot is missing the file " + entry.path());
                }
                files.add(readFile(entry, file, objects));
            }
            for (GitTreeValidator.RegionParts parts : regionParts) {
                GitRegionFile region = readRegion(parts, objects);
                regions.add(region);
                files.add(inventoryEntry(region.path(), region.index().sourceSize(), region.index().sourceSha256()));
            }
        }

        private WorldInventory.Entry readFile(GitTreeEntry entry, GitObjectStream.Header header, GitObjectStream objects)
                throws IOException, InterruptedException, GitStorageException {
            if (header.size() < GitLfsPointer.MAXIMUM_BYTES) {
                byte[] bytes = objects.bytes(header, GitLfsPointer.MAXIMUM_BYTES);
                Optional<GitLfsPointer> pointer = GitLfsPointer.parse(bytes);
                if (pointer.isPresent()) {
                    lfsFiles.put(entry.path(), pointer.get());
                    return inventoryEntry(entry.path(), pointer.get().size(), pointer.get().sha256());
                }
                if (restore.isPresent()) {
                    try (OutputStream target = create(restore.get().staging(), entry.path())) {
                        target.write(bytes);
                    }
                }
                return inventoryEntry(entry.path(), bytes.length, Digests.hex(Digests.sha256().digest(bytes)));
            }
            try (OutputStream target = restore.isPresent()
                    ? create(restore.get().staging(), entry.path())
                    : OutputStream.nullOutputStream()) {
                return inventoryEntry(entry.path(), header.size(), objects.copy(header, target));
            }
        }

        GitSnapshotManifest manifest() {
            return manifest;
        }

        WorldInventory inventory() throws GitStorageException {
            try {
                return WorldInventory.create(files);
            } catch (IllegalArgumentException exception) {
                throw new GitStorageException("The Git snapshot holds files that cannot be restored: "
                        + exception.getMessage(), exception);
            }
        }

        private static GitSnapshotManifest decode(byte[] manifest) throws GitStorageException {
            try {
                return GitSnapshotManifestCodec.decode(manifest);
            } catch (IOException exception) {
                throw new GitStorageException("The Git snapshot's manifest cannot be read", exception);
            }
        }

        private static WorldInventory.Entry inventoryEntry(String path, long size, String sha256)
                throws GitStorageException {
            try {
                return new WorldInventory.Entry(path, size, sha256);
            } catch (IllegalArgumentException exception) {
                throw new GitStorageException("The Git snapshot holds a file that cannot be restored: "
                        + exception.getMessage(), exception);
            }
        }
    }
}
