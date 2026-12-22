package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.ui.model.BackupText;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.BackupWorldEntry;
import dev.ishaanko.worldarchive.ui.model.Paging;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/** The worlds that have backups, including archived ones whose save is gone. */
public final class BackupWorldsScreen extends ColumnScreen {
    private static final int MAXIMUM_FOOTER_BUTTON_WIDTH = 82;

    private final BackupClientFacade facade;
    private final ScreenCalls loads = new ScreenCalls(this);
    private final ScreenCalls notices = new ScreenCalls(this);
    /** A claim scans the world's storage, so each world is claimed once, not on every return to this screen. */
    private final Set<WorldId> claimed = new HashSet<>();
    private final Set<WorldId> storageReviews = new HashSet<>();
    private List<BackupWorldEntry> worlds = List.of();
    private Component status =
            Component.translatable("screen.worldarchive.worlds.loading").withStyle(ChatFormatting.GRAY);
    private boolean loading = true;
    private int page;

    public BackupWorldsScreen(Screen parent, BackupClientFacade facade) {
        super(Component.translatable("screen.worldarchive.worlds.title"), parent, 220, 420, 20);
        this.facade = facade;
    }

    @Override
    public void added() {
        super.added();
        loading = true;
        loads.dropPending();
        loads.start(facade::backupWorlds, this::showWorlds, failure -> {
            // Unreadable settings, for one, say why and that Settings can fix or reset them.
            loading = false;
            worlds = List.of();
            status = FailureMessages.status(failure);
            rebuildWidgets();
        });
    }

    @Override
    protected void init() {
        addTitle(12);
        if (worlds.isEmpty()) {
            addText(status, 54, 4);
        }
        int fitting = Math.min(8, (height - 116) / ROW_HEIGHT);
        Paging paging = addPage(worlds, page, fitting, 38, ROW_HEIGHT, this::addWorld);
        page = paging.pageIndex();
        addFooter(paging);
    }

    private void showWorlds(List<BackupWorldEntry> loaded) {
        loading = false;
        worlds = loaded;
        status = worlds.isEmpty()
                ? Component.translatable("screen.worldarchive.worlds.empty").withStyle(ChatFormatting.GRAY)
                : Component.empty();
        page = 0;
        rebuildWidgets();
        for (BackupWorldEntry entry : worlds) {
            WorldId worldId = entry.context().worldId();
            if (claimed.add(worldId)) {
                // A notice that arrives while another screen is open is kept for the next showing.
                notices.start(
                        () -> facade.claimStorageReviewNotice(worldId),
                        recommended -> {
                            if (keepNotice(worldId, recommended)) {
                                rebuildWidgets();
                            }
                        },
                        _ -> {
                        },
                        recommended -> keepNotice(worldId, recommended));
            }
        }
    }

    private boolean keepNotice(WorldId worldId, boolean recommended) {
        return recommended && storageReviews.add(worldId);
    }

    private void addWorld(BackupWorldEntry entry, int y) {
        BackupWorldContext world = entry.context();
        boolean review = storageReviews.contains(world.worldId());
        Component tooltip = entry.recoveryOnly()
                ? Component.translatable("screen.worldarchive.worlds.archived_tooltip")
                : Component.literal(world.worldDirectory().toString());
        if (review) {
            tooltip = tooltip.copy()
                    .append("\n")
                    .append(Component.translatable("screen.worldarchive.worlds.review_tooltip"));
        }
        addButton(worldLabel(entry, review), left(), y, contentWidth(),
                () -> show(new BackupBrowserScreen(this, world, facade)))
                .setTooltip(Tooltip.create(tooltip));
    }

    private static Component worldLabel(BackupWorldEntry entry, boolean review) {
        BackupWorldContext world = entry.context();
        Component name = Component.literal(world.displayName() + " [" + world.worldId().displayCode() + "]");
        Component count = entry.backupCount() == 1
                ? Component.translatable("screen.worldarchive.worlds.one_backup")
                : Component.translatable("screen.worldarchive.worlds.backups", entry.backupCount());
        MutableComponent label = entry.recoveryOnly()
                ? Component.translatable("screen.worldarchive.worlds.archived", name)
                : name.copy();
        label.append(BackupText.SEPARATOR).append(count);
        entry.lastBackupAt().ifPresent(last -> label.append(BackupText.SEPARATOR + BackupText.dateTime(last)));
        if (review) {
            label.append(BackupText.SEPARATOR).append(Component.translatable("screen.worldarchive.worlds.review"));
        }
        return label;
    }

    private void addFooter(Paging paging) {
        List<Button> buttons = new ArrayList<>(Widgets.pageButtons(paging, index -> {
            page = index;
            rebuildWidgets();
        }));
        buttons.forEach(button -> button.active &= !loading);
        buttons.add(Widgets.button(Component.translatable("screen.worldarchive.worlds.import"),
                () -> show(new BackupImportScreen(this, facade))));
        buttons.add(Widgets.button(Component.translatable("screen.worldarchive.worlds.settings"),
                () -> facade.openSettings(this)));
        buttons.add(Widgets.button(Component.translatable("screen.worldarchive.worlds.done"), this::onClose));
        int buttonWidth = Math.min(MAXIMUM_FOOTER_BUTTON_WIDTH, (contentWidth() - Widgets.GAP * 4) / 5);
        int rowWidth = buttonWidth * 5 + Widgets.GAP * 4;
        Widgets.row(left() + (contentWidth() - rowWidth) / 2, height - 28, rowWidth, buttons);
        buttons.forEach(this::addRenderableWidget);
    }
}
