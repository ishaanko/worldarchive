package dev.ishaanko.worldarchive.storage.git;



/** One ordinary file in a snapshot tree: its blob and its portable path. */
record GitTreeEntry(String objectId, String path) {
    GitTreeEntry {
        if (!GitRepository.isObjectId(objectId) || path.isEmpty()) {
            throw new IllegalArgumentException("Invalid Git tree entry");
        }
    }
}
