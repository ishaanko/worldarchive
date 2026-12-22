package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.storage.management.CleanupItem;
import dev.ishaanko.worldarchive.storage.management.CleanupPlan;
import dev.ishaanko.worldarchive.storage.management.CleanupRequest;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.Paging;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Lists every backup a cleanup will delete; it deletes only after the player checks that they reviewed them. */
final class CleanupConfirmationScreen extends ColumnScreen {
    private final Screen returnTo;
    private final BackupWorldContext world;
    private final BackupClientFacade facade;
    private final CleanupPlan plan;
    private final Set<BackupId> selected;
    private final List<CleanupItem> items;
    private final ScreenCalls calls = new ScreenCalls(this);
    private boolean acknowledged;
    private boolean busy;
    private int page;

    CleanupConfirmationScreen(
            Screen preview,
            Screen returnTo,
            BackupWorldContext world,
            BackupClientFacade facade,
            CleanupPlan plan,
            Set<BackupId> selected) {
        super(Component.translatable("screen.worldarchive.cleanup.confirm_title"), preview, 240, 440, 20);
        this.returnTo = returnTo;
        this.world = world;
        this.facade = facade;
        this.plan = plan;
        this.selected = Set.copyOf(selected);
        items = plan.items().stream().filter(item -> this.selected.contains(item.backupId())).toList();
    }

    @Override
    protected void init() {
        addTitle(9);
        addLine(Component.translatable("screen.worldarchive.cleanup.confirm_warning").withStyle(ChatFormatting.RED),
                31, 18);
        int fitting = Math.min(6, (height - 142) / ROW_HEIGHT);
        Paging paging = addPage(items, page, fitting, 56, ROW_HEIGHT, (item, y) -> addLine(
                Component.literal(CleanupPreviewScreen.row(plan, item)), y, 20)
                .setTooltip(Tooltip.create(CleanupPreviewScreen.details(item))));
        page = paging.pageIndex();
        addFooter(paging);
    }

    private void addFooter(Paging paging) {
        Component reviewed = Component.translatable("screen.worldarchive.cleanup.reviewed");
        addButton(Widgets.checkbox(acknowledged, reviewed), left(), height - 52, contentWidth(), () -> {
            acknowledged = !acknowledged;
            rebuildWidgets();
        }).active = !busy;

        List<Button> buttons = new ArrayList<>(Widgets.pageButtons(paging, index -> {
            page = index;
            rebuildWidgets();
        }));
        Button delete = Widgets.button(
                (items.size() == 1
                        ? Component.translatable("screen.worldarchive.cleanup.delete_one")
                        : Component.translatable("screen.worldarchive.cleanup.delete_many", items.size()))
                        .withStyle(ChatFormatting.RED),
                this::apply);
        delete.active = acknowledged;
        buttons.add(delete);
        buttons.add(Widgets.button(CommonComponents.GUI_BACK, this::onClose));
        buttons.forEach(button -> button.active &= !busy);
        addButtonRow(height - 28, buttons);
    }

    private void apply() {
        busy = true;
        rebuildWidgets();
        calls.start(
                () -> facade.applyCleanup(new CleanupRequest(plan.confirmationToken(), selected)),
                result -> show(CleanupResultScreen.succeeded(returnTo, world, plan, result)),
                failure -> show(CleanupResultScreen.failed(returnTo, world, failure)));
    }

    @Override
    boolean closable() {
        return !busy;
    }
}
