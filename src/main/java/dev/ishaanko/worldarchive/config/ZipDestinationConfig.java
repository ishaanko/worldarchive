package dev.ishaanko.worldarchive.config;

import java.nio.file.Path;
import java.util.Optional;

public record ZipDestinationConfig(boolean enabled, Optional<Path> destination, DestinationTriggerConfig triggers) {
    public ZipDestinationConfig {
        destination = destination.map(path -> path.toAbsolutePath().normalize());
    }

    public static ZipDestinationConfig defaults() {
        return new ZipDestinationConfig(true, Optional.empty(), DestinationTriggerConfig.defaults());
    }

    public ZipDestinationConfig withDestination(Optional<Path> destination) {
        return new ZipDestinationConfig(enabled, destination, triggers);
    }
}
