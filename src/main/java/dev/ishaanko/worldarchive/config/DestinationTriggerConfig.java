package dev.ishaanko.worldarchive.config;

import dev.ishaanko.worldarchive.model.BackupTrigger;

public record DestinationTriggerConfig(boolean manualEnabled, boolean worldExitEnabled, boolean scheduledEnabled) {
    public static DestinationTriggerConfig defaults() {
        return new DestinationTriggerConfig(true, true, true);
    }

    public boolean enabledFor(BackupTrigger trigger) {
        return switch (trigger) {
            case MANUAL -> manualEnabled;
            case WORLD_EXIT -> worldExitEnabled;
            case SCHEDULED -> scheduledEnabled;
        };
    }
}
