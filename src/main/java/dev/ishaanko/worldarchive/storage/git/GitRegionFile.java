package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.core.WorldInventory;
import java.util.Locale;
import java.util.SortedMap;

/** A region file that a snapshot stores as buckets, with nothing at the world path itself. */
record GitRegionFile(String path, RegionIndex index, SortedMap<Integer, GitLfsPointer> buckets) {
    static final String TREE_FOLDER = ".worldarchive/regions/";
    static final String INDEX_NAME = "index";

    boolean isOf(WorldInventory.Entry file) {
        return index.sourceSha256().equals(file.sha256()) && index.sourceSize() == file.size();
    }

    String indexPath() {
        return TREE_FOLDER + path + "/" + INDEX_NAME;
    }

    String bucketPath(int number) {
        return TREE_FOLDER + path + "/" + bucketName(number);
    }

    static String bucketName(int number) {
        return String.format(Locale.ROOT, "b%02d", number);
    }
}
