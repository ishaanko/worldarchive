package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.support.PathCollisions;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Rejects every tree entry that could not be restored as an ordinary world file on any system. */
final class GitTreeValidator {
    static final String MANIFEST_PATH = ".worldarchive-manifest.json";

    static final Set<String> INTERNAL_ROOT_NAMES = Set.of(
            ".worldarchive", MANIFEST_PATH, ".worldarchive.restore.lock");

    private static final int BUFFER_BYTES = 64 * 1_024;

    private static final Pattern BUCKET_NAME = Pattern.compile("b(0[0-9]|1[0-5])");

    private GitTreeValidator() {
    }

    record Listing(List<GitTreeEntry> files, List<RegionParts> regions) {
    }

    record RegionParts(String path, GitTreeEntry index, SortedMap<Integer, GitTreeEntry> buckets) {
    }

    static Listing read(InputStream listing) throws IOException, GitStorageException {
        List<GitTreeEntry> entries = new ArrayList<>();
        Map<String, RegionBuilder> regions = new LinkedHashMap<>();
        PathCollisions collisions = new PathCollisions();
        ByteArrayOutputStream entry = new ByteArrayOutputStream(256);
        byte[] buffer = new byte[BUFFER_BYTES];
        int read;
        while ((read = listing.read(buffer)) >= 0) {
            int start = 0;
            for (int index = 0; index < read; index++) {
                if (buffer[index] == 0) {
                    entry.write(buffer, start, index - start);
                    GitTreeEntry parsed = parse(entry.toString(StandardCharsets.UTF_8));
                    if (parsed.path().startsWith(GitRegionFile.TREE_FOLDER)) {
                        addRegionPart(parsed, regions);
                    } else {
                        if (!parsed.path().equals(MANIFEST_PATH)) {
                            requireRestorable(parsed.path(), collisions);
                        }
                        entries.add(parsed);
                    }
                    entry.reset();
                    start = index + 1;
                }
            }
            entry.write(buffer, start, read - start);
        }
        if (entry.size() > 0) {
            throw new GitStorageException("Git returned an incomplete tree listing");
        }
        List<RegionParts> parts = new ArrayList<>();
        for (Map.Entry<String, RegionBuilder> region : regions.entrySet()) {
            if (region.getValue().index == null) {
                throw new GitStorageException("The snapshot holds buckets of the region file " + region.getKey()
                        + " without its index; the snapshot is damaged");
            }
            requireRestorable(region.getKey(), collisions);
            parts.add(new RegionParts(region.getKey(), region.getValue().index, region.getValue().buckets));
        }
        return new Listing(entries, parts);
    }

    private static void addRegionPart(GitTreeEntry entry, Map<String, RegionBuilder> regions)
            throws GitStorageException {
        String path = entry.path();
        int slash = path.lastIndexOf('/');
        String name = path.substring(slash + 1);
        boolean index = name.equals(GitRegionFile.INDEX_NAME);
        if (slash < GitRegionFile.TREE_FOLDER.length() || !index && !BUCKET_NAME.matcher(name).matches()) {
            throw new GitStorageException("The snapshot holds " + path
                    + ", a name this WorldArchive does not know; the snapshot is damaged or from a newer version");
        }
        RegionBuilder region = regions.computeIfAbsent(
                path.substring(GitRegionFile.TREE_FOLDER.length(), slash), ignored -> new RegionBuilder());
        if (index) {
            region.index = entry;
        } else {
            region.buckets.put(Integer.parseInt(name.substring(1)), entry);
        }
    }

    private static void requireRestorable(String path, PathCollisions collisions) throws GitStorageException {
        try {
            PortablePath.requireGitSafe(path, INTERNAL_ROOT_NAMES);
            collisions.add(path, true);
        } catch (IllegalArgumentException exception) {
            throw new GitStorageException(
                    "The snapshot holds a file that cannot be restored: " + exception.getMessage(), exception);
        }
    }

    private static GitTreeEntry parse(String entry) throws GitStorageException {
        int tab = entry.indexOf('\t');
        String[] fields = tab < 0 ? new String[0] : entry.substring(0, tab).split(" ");
        if (fields.length != 3) {
            throw new GitStorageException("Git returned a malformed tree entry");
        }
        String path = entry.substring(tab + 1);
        switch (fields[0]) {
            case "100644", "100755" -> {
            }
            case "120000" -> throw new GitStorageException(
                    "The snapshot stores " + path + " as a link, which WorldArchive never restores");
            case "160000" -> throw new GitStorageException(
                    "The snapshot stores " + path + " as a nested Git repository, which WorldArchive cannot restore");
            default -> throw new GitStorageException(
                    "The snapshot stores " + path + " with the unsupported Git mode " + fields[0]);
        }
        if (!fields[1].equals("blob") || !GitRepository.isObjectId(fields[2])) {
            throw new GitStorageException("Git returned a malformed tree entry");
        }
        return new GitTreeEntry(fields[2], path);
    }

    private static final class RegionBuilder {
        private GitTreeEntry index;

        private final SortedMap<Integer, GitTreeEntry> buckets = new TreeMap<>();
    }
}
