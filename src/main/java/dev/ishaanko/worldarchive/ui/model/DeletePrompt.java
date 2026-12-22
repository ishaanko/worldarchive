package dev.ishaanko.worldarchive.ui.model;

import java.util.List;

/** What a delete confirmation says before anything is deleted. A label does not protect a backup from Delete. */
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

    /** Delete also removes these backups' copies on the Git remote. */
    public int onRemote() {
        return (int) rows.stream().filter(BackupRow::onRemote).count();
    }

    public int labeled() {
        return (int) rows.stream().filter(row -> row.label().isPresent()).count();
    }
}
