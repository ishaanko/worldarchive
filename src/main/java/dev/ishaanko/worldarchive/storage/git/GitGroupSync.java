package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupId;
import java.util.Optional;
import java.util.Set;

/**
 * What one shared upload did. A request that was too large ended before {@code nextGroup}; every backup before it
 * that is not synced needs a Sync of its own.
 */
public record GitGroupSync(Set<BackupId> synced, Optional<BackupId> nextGroup) {
}
