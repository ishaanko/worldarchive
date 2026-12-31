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

public final class RuntimeDestinationSelector implements BackupDestinationSelector {
    private final WorldArchiveConfig config;
    private final List<BackupBackend> backends;
    private volatile Optional<GitCheck> gitCheck = Optional.empty();

    RuntimeDestinationSelector(WorldArchiveConfig config, List<BackupBackend> backends) {
        this.config = config;
        this.backends = List.copyOf(backends);
    }

    record GitCheck(boolean available, Optional<String> warning) {
    }

    @Override
    public List<BackupBackend> select(CreateBackupRequest request) {
        return configured(request).stream()
                .filter(backend -> backend.destinationType() != DestinationType.GIT
                        || gitCheck.filter(GitCheck::available).isPresent())
                .toList();
    }

    boolean hasConfiguredDestination(CreateBackupRequest request) {
        return !configured(request).isEmpty();
    }

    void gitCheck(GitCheck checked) {
        gitCheck = Optional.of(checked);
    }

    Optional<GitCheck> gitCheck() {
        return gitCheck;
    }

    public Optional<String> warning() {
        return gitCheck.flatMap(GitCheck::warning);
    }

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
