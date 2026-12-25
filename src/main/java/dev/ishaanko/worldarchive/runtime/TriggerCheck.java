package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.core.CreateBackupRequest;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import java.util.Arrays;
import java.util.Optional;

public final class TriggerCheck {
    private TriggerCheck() {
    }

    public enum Reason {
        STORAGE_PROBLEM,
        IDENTITY_ELSEWHERE,
        WORLD_OFF,
        TRIGGER_OFF,
        GIT_MISSING;

        public boolean silentFor(BackupTrigger trigger) {
            return trigger != BackupTrigger.MANUAL && (this == WORLD_OFF || this == TRIGGER_OFF);
        }
    }

    public sealed interface Decision {
        record Proceed(CreateBackupRequest request) implements Decision {
        }

        record Refused(Reason reason, String message) implements Decision {
        }
    }

    public static Decision evaluate(
            RuntimeState state,
            Optional<String> storageIssue,
            BackupWorldContext world,
            BackupTrigger trigger,
            Optional<String> label) {
        return evaluate(state, storageIssue, new CreateBackupRequest(
                world.worldId(), world.worldDirectory(), world.displayName(), label, trigger));
    }

    static Decision evaluate(RuntimeState state, Optional<String> storageIssue, CreateBackupRequest request) {
        if (storageIssue.isPresent()) {
            return new Decision.Refused(Reason.STORAGE_PROBLEM, storageIssue.get());
        }
        boolean selected;
        try {
            selected = !state.selector().select(request).isEmpty();
        } catch (IllegalArgumentException identityElsewhere) {
            return new Decision.Refused(Reason.IDENTITY_ELSEWHERE, "WorldArchive settings link this world's backups"
                    + " to another folder. Open the world list once so WorldArchive can update them, then try again.");
        }
        if (selected) {
            return new Decision.Proceed(request);
        }
        if (state.config().world(request.worldId()).filter(configured -> !configured.enabled()).isPresent()) {
            return new Decision.Refused(Reason.WORLD_OFF, "Backups are off for this world in WorldArchive settings.");
        }
        if (state.selector().hasConfiguredDestination(request)) {
            return new Decision.Refused(Reason.GIT_MISSING, state.selector().warning()
                    .orElse("Git backups are off until WorldArchive has checked Git. Try again in a moment."));
        }
        return new Decision.Refused(Reason.TRIGGER_OFF, "No backup destination takes " + name(request.trigger())
                + " backups. Turn one on in WorldArchive settings.");
    }

    public static boolean anyDestinationTakes(WorldArchiveConfig config, BackupTrigger trigger) {
        return Arrays.stream(DestinationType.values())
                .anyMatch(type -> RuntimeDestinationSelector.takes(config, type, trigger));
    }

    private static String name(BackupTrigger trigger) {
        return switch (trigger) {
            case MANUAL -> "manual";
            case SCHEDULED -> "scheduled";
            case WORLD_EXIT -> "world-exit";
        };
    }
}
