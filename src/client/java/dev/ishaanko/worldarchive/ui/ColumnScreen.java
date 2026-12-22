package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.ui.model.Paging;
import dev.ishaanko.worldarchive.ui.model.ScreenGeometry;
import java.util.List;
import java.util.function.ObjIntConsumer;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** A screen laid out in one centered column that returns to the screen it came from. */
abstract class ColumnScreen extends Screen {
    static final int ROW_HEIGHT = 24;

    protected final Screen parent;
    private final int minimumWidth;
    private final int maximumWidth;
    private final int margin;

    ColumnScreen(Component title, Screen parent, int minimumWidth, int maximumWidth, int margin) {
        super(title);
        this.parent = parent;
        this.minimumWidth = minimumWidth;
        this.maximumWidth = maximumWidth;
        this.margin = margin;
    }

    final int contentWidth() {
        return ScreenGeometry.contentWidth(width, minimumWidth, maximumWidth, margin);
    }

    final int left() {
        return ScreenGeometry.centerX(width, contentWidth());
    }

    final void addTitle(int y) {
        addRenderableOnly(Widgets.title(font, left(), y, contentWidth(), 20, title));
    }

    final StringWidget addLine(Component text, int y, int lineHeight) {
        return addRenderableOnly(new StringWidget(left(), y, contentWidth(), lineHeight, text, font));
    }

    final void addText(Component text, int y, int maximumRows) {
        addRenderableOnly(new MultiLineTextWidget(left(), y, text, font)
                .setMaxWidth(contentWidth())
                .setMaxRows(maximumRows));
    }

    final MultiLineTextWidget centeredText(Component text, int y) {
        MultiLineTextWidget widget = new MultiLineTextWidget(left(), y, text, font)
                .setMaxWidth(contentWidth())
                .setCentered(true);
        widget.setWidth(contentWidth());
        return widget;
    }

    final Button addButton(Component label, int x, int y, int buttonWidth, Runnable onPress) {
        Button button = Widgets.button(label, onPress);
        button.setRectangle(buttonWidth, 20, x, y);
        return addRenderableWidget(button);
    }

    final void addButtonRow(int y, List<Button> buttons) {
        Widgets.row(left(), y, contentWidth(), buttons);
        buttons.forEach(this::addRenderableWidget);
    }

    /** A confirm button and Cancel, side by side. */
    final void addChoice(Component confirmLabel, Runnable confirm, int y) {
        int buttonWidth = Math.min(150, Math.max(80, (contentWidth() - 6) / 2));
        addButton(confirmLabel, width / 2 - buttonWidth - 3, y, buttonWidth, confirm);
        addButton(CommonComponents.GUI_CANCEL, width / 2 + 3, y, buttonWidth, this::onClose);
    }

    /** Adds the requested page of rows from {@code top} down and returns the page that was shown. */
    final <T> Paging addPage(
            List<T> items, int requestedPage, int fitting, int top, int step, ObjIntConsumer<T> addRow) {
        Paging paging = Paging.of(items.size(), fitting, requestedPage);
        int y = top;
        for (T item : paging.slice(items)) {
            addRow.accept(item, y);
            y += step;
        }
        return paging;
    }

    final void show(Screen screen) {
        minecraft.setScreenAndShow(screen);
    }

    final void rebuildIfInitialized() {
        if (width > 0 && height > 0) {
            rebuildWidgets();
        }
    }

    /** False while leaving would abandon work that must finish. */
    boolean closable() {
        return true;
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return closable();
    }

    @Override
    public void onClose() {
        if (closable()) {
            show(parent);
        }
    }
}
