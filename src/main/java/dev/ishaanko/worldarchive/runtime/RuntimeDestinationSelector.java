package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.config.DestinationTriggerConfig;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.core.BackupBackend;
import dev.ishaanko.worldarchive.core.BackupDestinationSelector;
import dev.ishaanko.worldarchive.core.CreateBackupRequest;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import java.util.List;
import java.util.Optional;

/**
 * Picks the destinations the settings turn on for a request. Git stays off until Git and Git LFS were checked, so
 * ZIP backups keep working on a computer without Git.
 */
public final class RuntimeDestinationSelector implements BackupDestinationSelector {
    private final WorldArchiveConfig config;
    private final List<BackupBackend> backends;
    private volatile GitTools gitTools = GitTools.UNCHECKED;

    RuntimeDestinationSelector(WorldArchiveConfig config, List<BackupBackend> backends) {
        this.config = config;
        this.backends = List.copyOf(backends);
    }

    enum GitTools {
        UNCHECKED,
        AVAILABLE,
        MISSING,
        CHECK_FAILED,
        TURNED_OFF
    }

    /**
     * @throws IllegalArgumentException when the settings bind the request's world identity to another folder
     */
    @Override
    public List<BackupBackend> select(CreateBackupRequest request) {
        return configured(request).stream()
                .filter(backend -> backend.destinationType() != DestinationType.GIT || gitTools == GitTools.AVAILABLE)
                .toList();
    }

    /** True when the settings turn on a destination for the request, whether or not Git works. */
    boolean hasConfiguredDestination(CreateBackupRequest request) {
        return !configured(request).isEmpty();
    }

    void gitTools(GitTools checked) {
        gitTools = checked;
    }

    GitTools gitTools() {
        return gitTools;
    }

    /** Why Git backups are off although the settings turn them on; empty when they are not off. */
    public Optional<String> warning() {
        return switch (gitTools) {
            case MISSING -> Optional.of(
                    "Git backups are off because Git or Git LFS is missing. Install both, then restart the game.");
            case CHECK_FAILED -> Optional.of(
                    "Git backups are off because WorldArchive could not check Git. Restart the game to try again.");
            case UNCHECKED, AVAILABLE, TURNED_OFF -> Optional.empty();
        };
    }

    /** True when the destination is on and takes backups from the trigger, and the trigger is on at all. */
    static boolean takes(WorldArchiveConfig config, DestinationType type, BackupTrigger trigger) {
        DestinationTriggerConfig triggers = switch (type) {
            case GIT -> config.git().triggers();
            case ZIP -> config.zip().triggers();
        };
        boolean enabled = switch (type) {
            case GIT -> config.git().enabled();
            case ZIP -> config.zip().enabled();
        };
        return enabled && config.triggers().enabledFor(trigger) && triggers.enabledFor(trigger);
    }

    private List<BackupBackend> configured(CreateBackupRequest request) {
        for (WorldConfig world : config.worlds()) {
            if (world.worldId().equals(request.worldId())) {
                if (!world.path().equals(request.worldDirectory())) {
                    throw new IllegalArgumentException("World identity is configured for a different source folder");
                }
                if (!world.enabled()) {
                    return List.of();
                }
            }
        }
        return backends.stream()
                .filter(backend -> takes(config, backend.destinationType(), request.trigger()))
                .toList();
    }
}
