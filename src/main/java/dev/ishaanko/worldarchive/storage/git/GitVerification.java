package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupManifest;
import java.util.Optional;

public record GitVerification(Optional<BackupManifest> manifest, boolean valid, String message) {
    static GitVerification verified(BackupManifest manifest) {
        return new GitVerification(Optional.of(manifest), true, "Git and Git LFS objects verified");
    }

    static GitVerification failed(String message) {
        return new GitVerification(Optional.empty(), false, message);
    }
}
