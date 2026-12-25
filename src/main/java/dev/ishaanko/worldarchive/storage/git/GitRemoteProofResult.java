package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupId;
import java.util.Map;

/**
 * @param copies what the remote gives back for each backup that was proven
 * @param problems why each other backup was not
 */
public record GitRemoteProofResult(Map<BackupId, GitProvenCopy> copies, Map<BackupId, String> problems) {
}
