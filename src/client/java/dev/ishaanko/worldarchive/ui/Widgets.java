package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.ui.model.Paging;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.network.chat.Component;

public final class Widgets {
    static final int GAP = 4;
    private static final int LABEL_PADDING = 8;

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

    /** All of one width, unless a label needs more: then the others give up the space that they do not need. */
    static void row(Font font, int x, int y, int width, List<? extends AbstractWidget> widgets) {
        int available = width - GAP * (widgets.size() - 1);
        int each = Math.max(1, available / widgets.size());
        int[] needed = widgets.stream().mapToInt(widget -> font.width(widget.getMessage()) + LABEL_PADDING).toArray();
        int spare = (available - IntStream.of(needed).sum()) / widgets.size();
        boolean shared = spare >= 0 && IntStream.of(needed).anyMatch(one -> one > each);
        int left = x;
        for (int index = 0; index < needed.length; index++) {
            int own = shared ? needed[index] + spare : each;
            widgets.get(index).setRectangle(own, widgets.get(index).getHeight(), left, y);
            left += own + GAP;
        }
    }

    static Component backupCount(int backups) {
        return backups == 1
                ? Component.translatable("screen.worldarchive.worlds.one_backup")
                : Component.translatable("screen.worldarchive.worlds.backups", backups);
    }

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
