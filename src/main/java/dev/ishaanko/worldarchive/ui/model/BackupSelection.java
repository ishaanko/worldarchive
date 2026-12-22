package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.BackupId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class BackupSelection {
    private final Set<BackupId> selected = new LinkedHashSet<>();
    private BackupId anchor;

    public enum Click {
        SELECT,
        TOGGLE,
        EXTEND
    }

    public void click(BackupId clicked, Click click, List<BackupId> page) {
        if (click == Click.EXTEND && anchor != null) {
            selected.addAll(range(page, anchor, clicked));
            return;
        }
        if (click == Click.TOGGLE) {
            if (!selected.remove(clicked)) {
                selected.add(clicked);
            }
        } else {
            selected.clear();
            selected.add(clicked);
        }
        anchor = clicked;
    }

    public boolean coversAll(List<BackupId> matching) {
        return !matching.isEmpty() && selected.containsAll(matching);
    }

    public void selectAllOrClear(List<BackupId> matching) {
        boolean clear = coversAll(matching);
        selected.clear();
        if (!clear) {
            selected.addAll(matching);
        }
    }

    public void retain(Set<BackupId> listed) {
        selected.retainAll(listed);
        if (anchor != null && !listed.contains(anchor)) {
            anchor = null;
        }
    }

    public boolean contains(BackupId backupId) {
        return selected.contains(backupId);
    }

    public int size() {
        return selected.size();
    }

    public List<BackupRow> rows(List<BackupRow> rows) {
        return rows.stream().filter(row -> selected.contains(row.backupId())).toList();
    }

    private static List<BackupId> range(List<BackupId> page, BackupId from, BackupId to) {
        int start = page.indexOf(from);
        int end = page.indexOf(to);
        if (start < 0 || end < 0) {
            return List.of(to);
        }
        return page.subList(Math.min(start, end), Math.max(start, end) + 1);
    }
}
