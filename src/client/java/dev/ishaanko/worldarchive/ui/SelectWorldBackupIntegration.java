package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.BackupWorldSelection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.network.chat.Component;

public final class SelectWorldBackupIntegration {
    private static volatile BackupWorldSelection lastSelection;

    private SelectWorldBackupIntegration() {
    }

    public static void register(BackupClientFacade facade) {
        WorldScreenButtons.register(SelectWorldScreen.class,
                (minecraft, screen) -> new Buttons(minecraft, screen, facade));
    }

    static Optional<BackupWorldSelection> lastSelection() {
        return Optional.ofNullable(lastSelection);
    }

    private static final class Buttons extends WorldScreenButtons<SelectWorldScreen> {
        private static final int MAXIMUM_BAR_WIDTH = 620;

        private WorldSelectionList worldList;
        private Button backups;
        private BackupWorldSelection selected;

        private Buttons(Minecraft minecraft, SelectWorldScreen screen, BackupClientFacade facade) {
            super(minecraft, screen, facade, "screen.worldarchive.select_world.no_world");
        }

        @Override
        void install(int width, int height) {
            if (backups != null) {
                Screens.getWidgets(screen).remove(backups);
            }
            selected = null;
            worldList = Screens.getWidgets(screen).stream()
                    .filter(WorldSelectionList.class::isInstance)
                    .map(WorldSelectionList.class::cast)
                    .findFirst()
                    .orElse(null);
            backups = Widgets.button(
                    Component.translatable("screen.worldarchive.select_world.backups"), this::openBrowser);
            backups.setRectangle(100, 20, Math.max(10, (width - 100) / 2), Math.max(5, height - 28));
            disable(Component.translatable("screen.worldarchive.select_world.no_world"));
            Screens.getWidgets(screen).add(backups);
            layout();
            tick();
        }

        @Override
        void tick() {
            Optional<BackupWorldSelection> candidate = Optional.ofNullable(worldList)
                    .flatMap(WorldSelectionList::getSelectedOpt)
                    .filter(WorldSelectionList.WorldListEntry::canInteract)
                    .flatMap(this::selectionFor);
            if (!candidate.equals(Optional.ofNullable(selected))) {
                selected = candidate.orElse(null);
                lastSelection = selected;
                pick(candidate);
            }
        }

        private Optional<BackupWorldSelection> selectionFor(WorldSelectionList.WorldListEntry entry) {
            try {
                String storageName = entry.getLevelName();
                return Optional.of(new BackupWorldSelection(
                        minecraft.getLevelSource().getLevelPath(storageName),
                        minecraft.getLevelSource().getBaseDir(),
                        storageName,
                        entry.getLevelSummary().getLevelName()));
            } catch (IllegalArgumentException exception) {
                return Optional.empty();
            }
        }

        @Override
        void enable(BackupWorldContext context) {
            backups.active = true;
            backups.setTooltip(Tooltip.create(Component.translatable(
                    "screen.worldarchive.select_world.tooltip", context.displayName())));
        }

        @Override
        void disable(Component reason) {
            backups.active = false;
            backups.setTooltip(Tooltip.create(reason));
        }

        @Override
        void layout() {
            List<Button> vanilla = Screens.getWidgets(screen).stream()
                    .filter(Button.class::isInstance)
                    .map(Button.class::cast)
                    .filter(button -> button != backups)
                    .toList();
            int bottomY = vanilla.stream().mapToInt(AbstractWidget::getY).max().orElse(backups.getY());
            List<Button> row = vanilla.stream()
                    .filter(button -> Math.abs(button.getY() - bottomY) <= 2)
                    .sorted(Comparator.comparingInt(AbstractWidget::getX))
                    .collect(Collectors.toList());
            if (row.isEmpty()) {
                backups.setRectangle(
                        100, 20, Math.max(10, (screen.width - 100) / 2), Math.max(5, screen.height - 28));
                return;
            }
            row.add(row.size() - 1, backups);
            int gap = Widgets.GAP;
            int totalWidth = Math.min(MAXIMUM_BAR_WIDTH, Math.max(200, screen.width - 20));
            int buttonWidth = Math.max(32, (totalWidth - gap * (row.size() - 1)) / row.size());
            row.forEach(button -> button.setRectangle(buttonWidth, 20, 0, bottomY));
            center(row, gap);
            // Vanilla spaces the row above by the widths that this row had, so after a resize it would drift apart.
            center(vanilla.stream()
                    .filter(button -> button.getY() < bottomY - 2 && button.getBottom() >= bottomY - 8)
                    .sorted(Comparator.comparingInt(AbstractWidget::getX))
                    .toList(), 8);
        }

        private void center(List<Button> row, int gap) {
            int totalWidth = row.stream().mapToInt(Button::getWidth).sum() + gap * (row.size() - 1);
            int x = (screen.width - totalWidth) / 2;
            for (Button button : row) {
                button.setX(x);
                x += button.getWidth() + gap;
            }
        }
    }
}
