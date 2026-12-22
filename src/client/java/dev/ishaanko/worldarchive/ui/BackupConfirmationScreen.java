package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.ui.model.ScreenGeometry;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Asks once before an action; the action runs at most once. */
final class BackupConfirmationScreen extends ColumnScreen {
    private final Component prompt;
    private final Component confirmLabel;
    private final Runnable confirmed;
    private boolean consumed;

    BackupConfirmationScreen(
            Screen parent, Component title, Component prompt, Component confirmLabel, Runnable confirmed) {
        super(title, parent, 180, 420, 24);
        this.prompt = prompt;
        this.confirmLabel = confirmLabel;
        this.confirmed = confirmed;
    }

    @Override
    protected void init() {
        addTitle(ScreenGeometry.anchorMiddle(12, height, -72));
        MultiLineTextWidget text = addRenderableOnly(
                centeredText(prompt, ScreenGeometry.anchorMiddle(38, height, -44)));
        addChoice(confirmLabel, this::confirm,
                Math.min(height - 28, Math.max(height / 2 + 30, text.getBottom() + 16)));
    }

    private void confirm() {
        if (!consumed) {
            consumed = true;
            confirmed.run();
        }
    }

    @Override
    boolean closable() {
        return !consumed;
    }
}
