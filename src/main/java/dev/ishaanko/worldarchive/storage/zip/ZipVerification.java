package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.model.BackupManifest;
import java.util.List;
import java.util.Optional;

/** Problems make the archive unusable as a backup; warnings, such as a missing checksum file, do not. */
public record ZipVerification(Optional<BackupManifest> manifest, List<String> problems, List<String> warnings) {
    static ZipVerification failed(String problem) {
        return new ZipVerification(Optional.empty(), List.of(problem), List.of());
    }

    public boolean valid() {
        return problems.isEmpty();
    }
}
