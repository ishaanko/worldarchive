package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.storage.management.CleanupItem;
import dev.ishaanko.worldarchive.storage.management.CleanupPlan;
import dev.ishaanko.worldarchive.ui.model.BackupText;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.CleanupSelection;
import dev.ishaanko.worldarchive.ui.model.Paging;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/** Lets the player choose which backups of a cleanup plan to delete. Nothing changes on this screen. */
final class CleanupPreviewScreen extends ColumnScreen {
    private final BackupWorldContext world;
    private final BackupClientFacade facade;
    private final CleanupPlan plan;
    private final CleanupSelection selection;
    private int page;

    CleanupPreviewScreen(Screen parent, BackupWorldContext world, BackupClientFacade facade, CleanupPlan plan) {
        super(Component.translatable("screen.worldarchive.cleanup.review_title"), parent, 240, 440, 20);
        this.world = world;
        this.facade = facade;
        this.plan = plan;
        selection = new CleanupSelection(plan);
    }

    @Override
    protected void init() {
        addTitle(9);
        addText(Component.translatable(plan.items().isEmpty()
                ? "screen.worldarchive.cleanup.nothing"
                : "screen.worldarchive.cleanup.choose"), 31, 2);
        int fitting = Math.min(7, (height - 132) / ROW_HEIGHT);
        Paging paging = addPage(plan.items(), page, fitting, 72, ROW_HEIGHT, (item, y) -> {
            Component label = Widgets.checkbox(
                    selection.contains(item.backupId()), Component.literal(row(plan, item)));
            addButton(label, left(), y, contentWidth(), () -> {
                selection.toggle(item.backupId());
                rebuildWidgets();
            }).setTooltip(Tooltip.create(details(item)));
        });
        page = paging.pageIndex();
        addFooter(paging);
    }

    private void addFooter(Paging paging) {
        CleanupSelection.Coverage coverage = selection.coverage();
        boolean reached = coverage == CleanupSelection.Coverage.REACHES_TARGET;
        MutableComponent total = Component.translatable("screen.worldarchive.cleanup.selected",
                selection.selected().size(), BackupText.bytes(selection.freedBytes()));
        if (!reached) {
            total.append(BackupText.SEPARATOR).append(Component.translatable(
                    coverage == CleanupSelection.Coverage.SELECT_MORE
                            ? "screen.worldarchive.cleanup.select_more"
                            : "screen.worldarchive.cleanup.rest_protected"));
        }
        addLine(total.withStyle(reached ? ChatFormatting.GRAY : ChatFormatting.YELLOW), height - 52, 16);

        List<Button> buttons = new ArrayList<>(Widgets.pageButtons(paging, index -> {
            page = index;
            rebuildWidgets();
        }));
        Button next = Widgets.button(CommonComponents.GUI_CONTINUE, () -> show(
                new CleanupConfirmationScreen(this, parent, world, facade, plan, selection.selected())));
        next.active = !selection.selected().isEmpty();
        buttons.add(next);
        buttons.add(Widgets.button(CommonComponents.GUI_CANCEL, this::onClose));
        addButtonRow(height - 28, buttons);
    }

    // The preview and the confirmation show the same text, so the player can match each row.
    static String row(CleanupPlan plan, CleanupItem item) {
        return BackupText.name(item.createdAt(), item.label())
                + BackupText.SEPARATOR + action(plan, item)
                + BackupText.SEPARATOR + text("screen.worldarchive.cleanup.row_changed", item.changedFileCount());
    }

    static Component details(CleanupItem item) {
        List<String> lines = new ArrayList<>();
        item.gitRef().ifPresent(ref -> lines.add(text("screen.worldarchive.cleanup.git_ref", ref)));
        item.zipArtifactId().ifPresent(id -> lines.add(text("screen.worldarchive.cleanup.zip_file", id)));
        lines.add(text("screen.worldarchive.cleanup.frees", BackupText.bytes(item.estimatedReclaimableBytes())));
        lines.add(item.removesRestorePoint()
                ? text("screen.worldarchive.cleanup.last_copy")
                : text("screen.worldarchive.cleanup.other_copy"));
        return Component.literal(String.join("\n", lines));
    }

    private static String action(CleanupPlan plan, CleanupItem item) {
        if (plan.protectedBackups().contains(item.backupId())) {
            return text("screen.worldarchive.cleanup.action_local_git");
        }
        if (item.removeGit() && item.removeZip()) {
            return text("screen.worldarchive.cleanup.action_git_zip");
        }
        return text(item.removeGit()
                ? "screen.worldarchive.cleanup.action_git"
                : "screen.worldarchive.cleanup.action_zip");
    }

    private static String text(String key, Object... args) {
        return Component.translatable(key, args).getString();
    }
}
