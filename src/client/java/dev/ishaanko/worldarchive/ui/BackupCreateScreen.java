package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.ui.model.ScreenGeometry;
import java.util.Optional;
import java.util.function.Consumer;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

/** Asks for an optional label before a manual backup. Enter in the label box creates it. */
final class BackupCreateScreen extends ColumnScreen {
    private final Consumer<Optional<String>> confirmed;
    private String label = "";
    private EditBox labelBox;
    private boolean consumed;

    BackupCreateScreen(Screen parent, Consumer<Optional<String>> confirmed) {
        super(Component.translatable("screen.worldarchive.create.title"), parent, 180, 400, 24);
        this.confirmed = confirmed;
    }

    @Override
    protected void init() {
        int top = ScreenGeometry.anchorMiddle(20, height, -74);
        addTitle(top);
        addRenderableOnly(centeredText(Component.translatable("screen.worldarchive.create.explanation"), top + 24));
        Component hint = Component.translatable("screen.worldarchive.create.label_hint");
        labelBox = new EditBox(font, left(), top + 52, contentWidth(), 20, hint);
        labelBox.setMaxLength(BackupManifest.MAXIMUM_LABEL_LENGTH);
        labelBox.setValue(label);
        labelBox.setHint(hint);
        labelBox.setResponder(value -> label = value);
        addRenderableWidget(labelBox);
        addChoice(Component.translatable("screen.worldarchive.create.create"), this::confirm, top + 82);
        setInitialFocus(labelBox);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.isConfirmation() && getFocused() == labelBox) {
            confirm();
            return true;
        }
        return super.keyPressed(event);
    }

    private void confirm() {
        if (!consumed) {
            consumed = true;
            confirmed.accept(Optional.of(label.strip()).filter(value -> !value.isEmpty()));
        }
    }

    @Override
    boolean closable() {
        return !consumed;
    }
}
