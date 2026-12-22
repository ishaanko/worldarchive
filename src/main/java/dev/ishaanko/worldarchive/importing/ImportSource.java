package dev.ishaanko.worldarchive.importing;

import dev.ishaanko.worldarchive.config.RemoteUrlPolicy;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.ImportSourceId;
import dev.ishaanko.worldarchive.model.WorldId;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

public record ImportSource(ImportSourceId id, Mode mode, String location, Map<BackupId, Binding> artifacts) {
    public ImportSource {
        // A ZIP_LINK location is never read, and a path from another platform must not make the registry unreadable.
        location = mode == Mode.ZIP_LINK ? location : RemoteUrlPolicy.validatePlain(location);
        artifacts = Map.copyOf(artifacts);
    }

    public static ImportSource git(ImportSourceId id, String remote, Map<BackupId, Binding> artifacts) {
        return new ImportSource(id, Mode.GIT_FULL_DOWNLOAD, remote, artifacts);
    }

    public Optional<Binding> artifact(BackupId backupId) {
        return Optional.ofNullable(artifacts.get(backupId));
    }

    // Persisted by name. Older releases wrote the first two.
    public enum Mode {
        ZIP_LINK,
        GIT_REMOTE_BACKED,
        GIT_FULL_DOWNLOAD
    }

    public record Binding(WorldId worldId, BackupId backupId, String locator, String fingerprint) {
        private static final Pattern FINGERPRINT = Pattern.compile("(?:[0-9a-f]{40}|[0-9a-f]{64})");

        public Binding {
            if (locator.isBlank() || locator.length() > 2_048 || locator.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("locator is blank, too long, or contains control characters");
            }
            if (!FINGERPRINT.matcher(fingerprint).matches()) {
                throw new IllegalArgumentException("Import artifact fingerprint is invalid");
            }
        }
    }
}
