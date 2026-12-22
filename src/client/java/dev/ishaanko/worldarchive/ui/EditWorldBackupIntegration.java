package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import java.util.List;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.worldselection.EditWorldScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Replaces the Make Backup and Backups Folder buttons of vanilla's Edit World screen. That screen does not expose its
 * world, so the world is the one last selected on Select World.
 */
public final class EditWorldBackupIntegration {
    private static final String NO_WORLD_KEY = "screen.worldarchive.edit_world.no_world";

    private EditWorldBackupIntegration() {
    }

    public static void register(BackupClientFacade facade) {
        WorldScreenButtons.register(EditWorldScreen.class,
                (minecraft, screen) -> new Buttons(minecraft, screen, facade));
    }

    /** A vanilla button and the WorldArchive button shown in its place. */
    private record Slot(Button vanillaButton, Button replacement) {
        private static final Slot EMPTY = new Slot(null, null);

        private void mirrorBounds() {
            if (vanillaButton != null && replacement != null) {
                ScreenRectangle bounds = vanillaButton.getRectangle();
                replacement.setRectangle(bounds.width(), bounds.height(), bounds.left(), bounds.top());
            }
        }

        private void apply(boolean enabled, Component tooltip) {
            if (replacement != null) {
                replacement.active = enabled;
                replacement.setTooltip(Tooltip.create(tooltip));
            }
        }
    }

    private static final class Buttons extends WorldScreenButtons<EditWorldScreen> {
        private Slot backup = Slot.EMPTY;
        private Slot backupFolder = Slot.EMPTY;

        private Buttons(Minecraft minecraft, EditWorldScreen screen, BackupClientFacade facade) {
            super(minecraft, screen, facade, NO_WORLD_KEY);
        }

        @Override
        void install(int width, int height) {
            backup = takeOver(backup, "selectWorld.edit.backup",
                    "screen.worldarchive.edit_world.make_backup", this::promptManualBackup);
            backupFolder = takeOver(backupFolder, "selectWorld.edit.backupFolder",
                    "screen.worldarchive.edit_world.backups", this::openBrowser);
            pick(SelectWorldBackupIntegration.lastSelection());
        }

        // After the first init the vanilla button is no longer in the widget list, so the slot remembers it.
        private Slot takeOver(Slot slot, String vanillaKey, String labelKey, Runnable action) {
            List<AbstractWidget> widgets = Screens.getWidgets(screen);
            Button vanillaButton = widgets.stream()
                    .filter(Button.class::isInstance)
                    .map(Button.class::cast)
                    .filter(button -> button.getMessage().getContents() instanceof TranslatableContents contents
                            && vanillaKey.equals(contents.getKey()))
                    .findFirst()
                    .orElse(slot.vanillaButton());
            if (vanillaButton == null) {
                return Slot.EMPTY;
            }
            int index = widgets.indexOf(vanillaButton);
            widgets.remove(vanillaButton);
            Button replacement = slot.replacement();
            if (replacement == null || !widgets.contains(replacement)) {
                replacement = Widgets.button(Component.translatable(labelKey), action);
                widgets.add(index < 0 || index > widgets.size() ? widgets.size() : index, replacement);
            }
            Slot seated = new Slot(vanillaButton, replacement);
            seated.mirrorBounds();
            return seated;
        }

        @Override
        void layout() {
            backup.mirrorBounds();
            backupFolder.mirrorBounds();
        }

        @Override
        void enable(BackupWorldContext context) {
            backup.apply(true, Component.translatable(
                    "screen.worldarchive.edit_world.make_backup_tooltip", context.displayName()));
            backupFolder.apply(true, Component.translatable(
                    "screen.worldarchive.edit_world.backups_tooltip", context.displayName()));
        }

        @Override
        void disable(Component reason) {
            backup.apply(false, reason);
            backupFolder.apply(false, reason);
        }

        private void promptManualBackup() {
            BackupWorldContext context = world;
            if (context == null) {
                disable(Component.translatable(NO_WORLD_KEY));
                return;
            }
            minecraft.setScreenAndShow(new BackupCreateScreen(screen, label -> minecraft.setScreenAndShow(
                    BackupOperationScreen.backupResult(
                            screen,
                            BackupOperation.CREATE,
                            Component.translatable("screen.worldarchive.browser.creating"),
                            listener -> facade.createManualBackup(context, label, listener)))));
        }
    }
}
