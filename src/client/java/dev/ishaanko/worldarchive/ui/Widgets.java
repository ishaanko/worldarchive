package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.ui.model.Paging;
import java.util.List;
import java.util.function.IntConsumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.network.chat.Component;

/** Widget factories shared with the settings screens. */
public final class Widgets {
    static final int GAP = 4;

    private Widgets() {
    }

    public static StringWidget title(Font font, int x, int y, int width, int height, Component title) {
        return new StringWidget(x, y, width, height, title.copy().withStyle(ChatFormatting.BOLD), font);
    }

    public static StringWidget label(Font font, int x, int y, int width, int height, Component text) {
        return new StringWidget(x, y, width, height, text, font);
    }

    static Button button(Component label, Runnable onPress) {
        return Button.builder(label, _ -> onPress.run()).build();
    }

    /** Places the widgets left to right at equal widths across {@code width}. */
    static void row(int x, int y, int width, List<? extends AbstractWidget> widgets) {
        int each = Math.max(1, (width - GAP * (widgets.size() - 1)) / widgets.size());
        int left = x;
        for (AbstractWidget widget : widgets) {
            widget.setRectangle(each, widget.getHeight(), left, y);
            left += each + GAP;
        }
    }

    /** Previous and Next. */
    static List<Button> pageButtons(Paging paging, IntConsumer showPage) {
        Button previous = button(Component.translatable("screen.worldarchive.page.previous"),
                () -> showPage.accept(paging.pageIndex() - 1));
        previous.active = paging.hasPrevious();
        Button next = button(Component.translatable("screen.worldarchive.page.next"),
                () -> showPage.accept(paging.pageIndex() + 1));
        next.active = paging.hasNext();
        return List.of(previous, next);
    }

    static Component checkbox(boolean checked, Component label) {
        return Component.literal(checked ? "[x] " : "[ ] ").append(label);
    }
}
