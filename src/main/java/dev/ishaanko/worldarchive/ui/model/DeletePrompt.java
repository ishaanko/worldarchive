package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.ArtifactOwnership;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SyncStatus;
import java.util.List;

public record DeletePrompt(List<BackupRow> rows) {
    public static final int MAXIMUM_SHOWN = 5;

    public int count() {
        return rows.size();
    }

    public List<BackupRow> shown() {
        return rows.subList(0, Math.min(rows.size(), MAXIMUM_SHOWN));
    }

    public int more() {
        return rows.size() - shown().size();
    }

    /** How many may have a copy on the world's remote. A delete removes it there without a look at the mark. */
    public int onRemote() {
        return (int) rows.stream().filter(row -> row.copies().stream().anyMatch(copy ->
                copy.destination() == DestinationType.GIT && copy.isDurable()
                        && copy.ownership() != ArtifactOwnership.EXTERNAL
                        && copy.syncStatus() != SyncStatus.NOT_CONFIGURED)).count();
    }

    public int labeled() {
        return (int) rows.stream().filter(row -> row.label().isPresent()).count();
    }
}
