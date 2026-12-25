package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.ui.model.BackupRow;
import dev.ishaanko.worldarchive.ui.model.BackupText;
import java.util.Optional;
import java.util.stream.Stream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;

final class BackupRowText {
    // The game does not keep a taller tooltip inside the window: at 854x480 this is all that fits next to a row.
    private static final int MAXIMUM_TOOLTIP_LINES = 8;

    private BackupRowText() {
    }

    static String title(BackupRow row) {
        String trigger = text(switch (row.trigger()) {
            case MANUAL -> "screen.worldarchive.row.trigger_manual";
            case WORLD_EXIT -> "screen.worldarchive.row.trigger_world_exit";
            case SCHEDULED -> "screen.worldarchive.row.trigger_scheduled";
        });
        return BackupText.name(row) + BackupText.SEPARATOR + trigger;
    }

    static String details(BackupRow row) {
        String stored = remote(row).map(remote -> storedIn(row) + " | " + remote).orElse(storedIn(row));
        return stored + " | " + BackupText.bytes(row.logicalSizeBytes());
    }

    /** Everything about the backup or, when that is too tall, only what its row cannot show. */
    static Component tooltip(BackupRow row) {
        StringBuilder everything = new StringBuilder(title(row)).append('\n').append(storedIn(row));
        remote(row).ifPresent(remote -> everything.append('\n').append(remote));
        row.uploadProblem().ifPresent(problem -> everything.append('\n').append(problem));
        everything.append('\n').append(text("screen.worldarchive.row.size", BackupText.bytes(row.logicalSizeBytes())));
        String id = '\n' + text("screen.worldarchive.row.backup_id", row.backupId().toString());
        String notInRow = row.uploadProblem().or(row::label).orElse("");
        return Stream.of(everything + id, notInRow + id)
                .map(Component::literal)
                .filter(text -> Tooltip.splitTooltip(Minecraft.getInstance(), text).size() <= MAXIMUM_TOOLTIP_LINES)
                .findFirst()
                .orElseGet(() -> Component.literal(notInRow));
    }

    static String promptLine(BackupRow row) {
        return title(row) + BackupText.SEPARATOR + byCopies(row,
                "screen.worldarchive.row.copies_git_and_zip",
                "screen.worldarchive.row.copies_git",
                "screen.worldarchive.row.copies_zip",
                "screen.worldarchive.row.copies_none");
    }

    private static String storedIn(BackupRow row) {
        return byCopies(row,
                "screen.worldarchive.row.saved_git_and_zip",
                "screen.worldarchive.row.saved_git",
                "screen.worldarchive.row.saved_zip",
                "screen.worldarchive.row.unavailable");
    }

    private static String byCopies(BackupRow row, String both, String git, String zip, String none) {
        boolean inZip = row.stored(DestinationType.ZIP);
        if (row.stored(DestinationType.GIT)) {
            return text(inZip ? both : git);
        }
        return text(inZip ? zip : none);
    }

    private static Optional<String> remote(BackupRow row) {
        if (!row.stored(DestinationType.GIT)) {
            return Optional.empty();
        }
        return Optional.ofNullable(switch (row.gitSync()) {
            case SYNCED -> "screen.worldarchive.row.remote_synced";
            case PENDING -> "screen.worldarchive.row.remote_pending";
            case FAILED -> "screen.worldarchive.row.remote_failed";
            case NOT_SYNCED -> "screen.worldarchive.row.remote_not_synced";
            case NOT_CONFIGURED -> null;
        }).map(BackupRowText::text);
    }

    private static String text(String key) {
        return Component.translatable(key).getString();
    }

    private static String text(String key, String argument) {
        return Component.translatable(key, argument).getString();
    }
}
