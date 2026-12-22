package dev.ishaanko.worldarchive.settings;

import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.ui.Widgets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

final class WorldSettingsPage {
    private static final int ROW_HEIGHT = 22;

    private final WorldArchiveSettingsScreen screen;
    // Kept so the red marks can change without a rebuild.
    private final Map<WorldId, Button> listButtons = new HashMap<>();
    private int page;
    private WorldId selectedWorldId;

    WorldSettingsPage(WorldArchiveSettingsScreen screen) {
        this.screen = screen;
    }

    WorldId selectedWorld() {
        return selectedWorldId;
    }

    void add(int x, int contentWidth, int pageSize) {
        listButtons.clear();
        List<WorldConfig> worlds = screen.draft.base().worlds();
        if (worlds.isEmpty()) {
            selectedWorldId = null;
            Component message = Component.translatable("screen.worldarchive.settings.no_worlds")
                    .withStyle(ChatFormatting.WHITE);
            screen.addText(new MultiLineTextWidget(x, 72, message, screen.settingsFont())
                    .setMaxWidth(contentWidth)
                    .setMaxRows(3));
            return;
        }
        WorldConfig selected = worlds.stream()
                .filter(world -> world.worldId().equals(selectedWorldId))
                .findFirst()
                .orElse(worlds.getFirst());
        selectedWorldId = selected.worldId();
        int listWidth = Math.min(180, Math.max(90, contentWidth / 4));
        int pageCount = Math.max(1, (worlds.size() + pageSize - 1) / pageSize);
        page = Math.min(page, pageCount - 1);
        addWorldList(worlds, x, listWidth, pageSize, pageCount);
        addEditor(selected, x + listWidth + 8, 53, contentWidth - listWidth - 8);
    }

    private void addWorldList(List<WorldConfig> worlds, int x, int width, int pageSize, int pageCount) {
        int start = page * pageSize;
        int end = Math.min(worlds.size(), start + pageSize);
        for (int index = start; index < end; index++) {
            WorldConfig world = worlds.get(index);
            boolean selected = world.worldId().equals(selectedWorldId);
            Button button = screen.addButton(listLabel(world), x, 53 + (index - start) * ROW_HEIGHT, width,
                    !screen.controlsLocked(), () -> select(world.worldId()));
            button.setOverrideRenderHighlightedSprite(() -> selected);
            button.setTooltip(Tooltip.create(Component.literal(world.path().toString())));
            listButtons.put(world.worldId(), button);
        }
        if (pageCount > 1) {
            addPageNavigation(worlds, x, width, pageSize, pageCount);
        }
    }

    void refreshWorldMarks() {
        for (WorldConfig world : screen.draft.base().worlds()) {
            Button button = listButtons.get(world.worldId());
            if (button != null) {
                button.setMessage(listLabel(world));
            }
        }
    }

    private Component listLabel(WorldConfig world) {
        String marker = world.worldId().equals(selectedWorldId) ? "> " : "";
        MutableComponent label = Component.literal(
                marker + folderName(world) + " [" + world.worldId().displayCode() + "]");
        return screen.validation.worldIssues().containsKey(world.worldId())
                ? label.withStyle(ChatFormatting.RED)
                : label;
    }

    private void addPageNavigation(List<WorldConfig> worlds, int x, int width, int pageSize, int pageCount) {
        int y = 53 + pageSize * ROW_HEIGHT;
        screen.addButton(Component.literal("<"), x, y, 20, page > 0 && !screen.controlsLocked(),
                () -> changePage(worlds, pageSize, page - 1));
        screen.addText(new StringWidget(
                x + 22,
                y,
                width - 44,
                20,
                Component.translatable("screen.worldarchive.settings.page", page + 1, pageCount),
                screen.settingsFont()));
        screen.addButton(Component.literal(">"), x + width - 20, y, 20,
                page + 1 < pageCount && !screen.controlsLocked(),
                () -> changePage(worlds, pageSize, page + 1));
    }

    private void select(WorldId worldId) {
        selectedWorldId = worldId;
        screen.transientStatus = Component.empty();
        screen.rebuild();
    }

    private void changePage(List<WorldConfig> worlds, int pageSize, int nextPage) {
        page = nextPage;
        select(worlds.get(page * pageSize).worldId());
    }

    private void addEditor(WorldConfig config, int x, int y, int width) {
        WorldId worldId = config.worldId();
        SettingsDraft.World world = screen.draft.world(worldId);
        screen.addText(Widgets.title(
                screen.settingsFont(),
                x,
                y,
                width,
                20,
                Component.literal(folderName(config) + "  [" + worldId.displayCode() + "]")));
        screen.addCheckbox("screen.worldarchive.settings.world_enabled", world.enabled,
                x, y + ROW_HEIGHT, width, enabled -> screen.draft.world(worldId).enabled = enabled)
                .setTooltip(Tooltip.create(Component.literal(config.path().toString())));
        screen.addTextRow("screen.worldarchive.settings.world_remote_url", world.remoteUrl,
                SettingsField.WORLD_REMOTE_URL, x, y + ROW_HEIGHT * 2, width, 2048,
                value -> screen.draft.world(worldId).remoteUrl = value)
                .setHint(Component.translatable("screen.worldarchive.settings.world_remote_hint"));
        boolean usesOverride = screen.draft.worldZipOverride(worldId);
        screen.addCheckbox("screen.worldarchive.settings.world_zip_default", usesOverride,
                x, y + ROW_HEIGHT * 3, width, useOverride -> {
                    screen.draft.setWorldZipOverride(worldId, useOverride);
                    screen.rebuild();
                });
        screen.addFolderRow("screen.worldarchive.settings.world_zip_destination", SettingsField.WORLD_ZIP_DESTINATION,
                x, y + ROW_HEIGHT * 4, width, Math.min(64, Math.max(32, width / 4)), usesOverride,
                () -> screen.draft.world(worldId).zipDestination,
                value -> screen.draft.world(worldId).zipDestination = value)
                .setHint(Component.translatable("screen.worldarchive.settings.world_zip_hint"));
    }

    private static String folderName(WorldConfig world) {
        return world.path().getFileName() == null
                ? world.path().toString()
                : world.path().getFileName().toString();
    }
}
