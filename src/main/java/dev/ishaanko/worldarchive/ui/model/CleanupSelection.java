package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.storage.management.CleanupItem;
import dev.ishaanko.worldarchive.storage.management.CleanupPlan;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The backups kept selected on the cleanup preview; all start selected. Protected backups give up their local Git copies
 * as one group, because the space only comes back once none of them keeps the shared history. Cleanup refuses a
 * selection that splits the group.
 */
public final class CleanupSelection {
    private final CleanupPlan plan;
    private final Set<BackupId> protectedGitGroup;
    private final Set<BackupId> selected = new HashSet<>();

    public enum Coverage {
        REACHES_TARGET,
        SELECT_MORE,
        /** Even every item would not reach the limit; the rest is protected. */
        REST_PROTECTED
    }

    public CleanupSelection(CleanupPlan plan) {
        this.plan = plan;
        protectedGitGroup = plan.items().stream()
                .filter(CleanupItem::removeGit)
                .map(CleanupItem::backupId)
                .filter(plan.protectedBackups()::contains)
                .collect(Collectors.toUnmodifiableSet());
        plan.items().forEach(item -> selected.add(item.backupId()));
    }

    public void toggle(BackupId backupId) {
        Set<BackupId> affected = protectedGitGroup.contains(backupId) ? protectedGitGroup : Set.of(backupId);
        if (selected.contains(backupId)) {
            selected.removeAll(affected);
        } else {
            selected.addAll(affected);
        }
    }

    public boolean contains(BackupId backupId) {
        return selected.contains(backupId);
    }

    public Set<BackupId> selected() {
        return Set.copyOf(selected);
    }

    public long freedBytes() {
        return plan.items().stream()
                .filter(item -> selected.contains(item.backupId()))
                .mapToLong(CleanupItem::estimatedReclaimableBytes)
                .sum();
    }

    public Coverage coverage() {
        if (Math.max(0, plan.currentBytes() - freedBytes()) <= plan.targetBytes()) {
            return Coverage.REACHES_TARGET;
        }
        return plan.targetReachable() ? Coverage.SELECT_MORE : Coverage.REST_PROTECTED;
    }
}
