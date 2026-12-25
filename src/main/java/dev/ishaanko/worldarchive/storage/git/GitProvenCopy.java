package dev.ishaanko.worldarchive.storage.git;

import java.util.Set;

/** A copy of a backup that was read in full. While it has this commit and these large files, it can be relied on. */
public record GitProvenCopy(String commitId, Set<GitLfsPointer> largeFiles) {
    /** For a backup that only has to stay listed, because another copy was proven. */
    public static GitProvenCopy listedOnly(String commitId) {
        return new GitProvenCopy(commitId, Set.of());
    }
}
