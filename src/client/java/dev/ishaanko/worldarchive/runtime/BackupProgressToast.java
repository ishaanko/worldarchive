package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.model.OperationProgress;
import java.util.List;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.toasts.Toast;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;

final class BackupProgressToast implements Toast {
    private static final Component TITLE =
            Component.literal("WorldArchive").withStyle(ChatFormatting.BOLD);

    private static final Component CANCEL_LABEL =
            Component.translatable("screen.worldarchive.backup_toast.cancel");

    private static final Component CANCELLING =
            Component.translatable("screen.worldarchive.backup_toast.cancelling");

    private static final int WIDTH = 200;
    private static final int TEXT_X = 8;
    private static final int TEXT_TOP = 19;
    private static final int LINE_HEIGHT = 10;
    private static final int MIN_ROWS = 2;
    // With more rows a toast needs more than the five slots there are, and would never be shown.
    private static final int MAX_ROWS = 13;
    private static final int BAR_SPACE = 8;
    private static final int BOTTOM_MARGIN = 3;
    private static final long FINISHED_VISIBLE_MS = 3_000;
    private static final long FINISHED_VISIBLE_MS_PER_ROW = 1_500;
    private static final int BACKGROUND = 0xF0161616;
    private static final int BORDER = 0xFFA0A0A0;
    private static final int TITLE_COLOR = 0xFFFFFFFF;
    private static final int RUNNING_COLOR = 0xFFC0C0C0;
    private static final int SUCCESS_COLOR = 0xFF55FF55;
    private static final int WARNING_COLOR = 0xFFFFFF55;
    private static final int ERROR_COLOR = 0xFFFF5555;
    private static final int BAR_BACKGROUND = 0xFF303030;
    private static final int BAR_PROGRESS = 0xFF5AAE61;
    private static final int BUTTON_TOP = 4;
    private static final int BUTTON_HEIGHT = 12;
    private static final int BUTTON_PADDING = 4;
    private static final int BUTTON_RIGHT_MARGIN = 6;
    private static final int BUTTON_BACKGROUND = 0xFF2A2A2A;
    private static final int BUTTON_BORDER = 0xFF808080;
    private static final int BUTTON_BORDER_HOVERED = 0xFFFFFFFF;
    private final Minecraft minecraft;
    private final Font font;
    private final Runnable cancel;
    private final AtomicReference<State> state;
    private final int buttonLeft;
    private final int buttonWidth;

    // Where the toast manager last placed this toast; render thread only.
    private float left;
    private float top;
    private boolean placed;
    private long hideAtVisibleMs = Long.MAX_VALUE;
    private Toast.Visibility visibility = Toast.Visibility.SHOW;
    private Component renderedMessage;
    private List<FormattedCharSequence> renderedLines = List.of();

    BackupProgressToast(Minecraft minecraft, Component message) {
        this(minecraft, message, null);
    }

    BackupProgressToast(Minecraft minecraft, Component message, Runnable cancel) {
        this.minecraft = minecraft;
        this.font = minecraft.font;
        this.cancel = cancel;
        this.state = new AtomicReference<>(new State(
                message, RUNNING_COLOR, OptionalDouble.empty(), cancel == null ? Phase.RUNNING : Phase.CANCELLABLE));
        this.buttonWidth = font.width(CANCEL_LABEL) + BUTTON_PADDING * 2;
        this.buttonLeft = WIDTH - BUTTON_RIGHT_MARGIN - buttonWidth;
    }

    void progress(OperationProgress progress) {
        Component message = Component.literal(progress.message());
        state.updateAndGet(current -> current.phase() == Phase.FINISHED || current.phase() == Phase.CANCELLING
                ? current
                : new State(message, RUNNING_COLOR, progress.fraction(), current.phase()));
    }

    /** The toast manager never gives a visible toast more slots, so one that needs more goes away: false. */
    boolean finish(Component message, Notice.Severity severity) {
        int color = switch (severity) {
            case SUCCESS -> SUCCESS_COLOR;
            case WARNING -> WARNING_COLOR;
            case ERROR -> ERROR_COLOR;
        };
        State finished = new State(message, color, OptionalDouble.of(1), Phase.FINISHED);
        if (slots(finished) > slots(state.get())) {
            visibility = Toast.Visibility.HIDE;
            return false;
        }
        state.set(finished);
        return true;
    }

    boolean mouseClicked(double mouseX, double mouseY) {
        if (!placed || state.get().phase() != Phase.CANCELLABLE || !overButton(mouseX, mouseY)) {
            return false;
        }
        cancel.run();
        state.updateAndGet(latest -> latest.phase() == Phase.FINISHED
                ? latest
                : new State(CANCELLING, RUNNING_COLOR, latest.fraction(), Phase.CANCELLING));
        return true;
    }

    @Override
    public Object getToken() {
        return this;
    }

    @Override
    public float xPos(int screenWidth, float visiblePortion) {
        left = Toast.super.xPos(screenWidth, visiblePortion);
        placed = true;
        return left;
    }

    @Override
    public float yPos(int firstSlotIndex) {
        // The default multiplies by the height, which puts a tall toast below its slots.
        top = firstSlotIndex * SLOT_HEIGHT;
        return top;
    }

    @Override
    public Toast.Visibility getWantedVisibility() {
        return visibility;
    }

    @Override
    public void update(ToastManager manager, long visibleTimeMs) {
        if (state.get().phase() != Phase.FINISHED) {
            return;
        }
        if (hideAtVisibleMs == Long.MAX_VALUE) {
            hideAtVisibleMs = visibleTimeMs + FINISHED_VISIBLE_MS
                    + FINISHED_VISIBLE_MS_PER_ROW * rows(state.get());
        }
        if (visibleTimeMs >= hideAtVisibleMs) {
            visibility = Toast.Visibility.HIDE;
        }
    }

    @Override
    public void extractRenderState(
            GuiGraphicsExtractor graphics,
            Font ignored,
            long visibleTimeMs) {
        State current = state.get();
        int height = height(current);
        graphics.fill(0, 0, WIDTH, height, BACKGROUND);
        graphics.outline(0, 0, WIDTH, height, BORDER);
        graphics.text(font, TITLE, TEXT_X, 7, TITLE_COLOR, false);
        if (current.phase() == Phase.CANCELLABLE) {
            renderButton(graphics);
        }
        int y = TEXT_TOP;
        for (FormattedCharSequence line : linesFor(current.message())) {
            graphics.text(font, line, TEXT_X, y, current.color(), false);
            y += LINE_HEIGHT;
        }
        if (current.phase() != Phase.FINISHED) {
            renderBar(graphics, height - BAR_SPACE + 1, current.fraction(), visibleTimeMs);
        }
    }

    private void renderButton(GuiGraphicsExtractor graphics) {
        boolean hovered = !minecraft.mouseHandler.isMouseGrabbed() && overButton(
                minecraft.mouseHandler.getScaledXPos(minecraft.getWindow()),
                minecraft.mouseHandler.getScaledYPos(minecraft.getWindow()));
        graphics.fill(
                buttonLeft,
                BUTTON_TOP,
                buttonLeft + buttonWidth,
                BUTTON_TOP + BUTTON_HEIGHT,
                BUTTON_BACKGROUND);
        graphics.outline(
                buttonLeft,
                BUTTON_TOP,
                buttonWidth,
                BUTTON_HEIGHT,
                hovered ? BUTTON_BORDER_HOVERED : BUTTON_BORDER);
        graphics.text(
                font,
                CANCEL_LABEL,
                buttonLeft + BUTTON_PADDING,
                BUTTON_TOP + 2,
                TITLE_COLOR,
                false);
    }

    private boolean overButton(double mouseX, double mouseY) {
        double x = mouseX - left;
        double y = mouseY - top;
        return x >= buttonLeft
                && x < buttonLeft + buttonWidth
                && y >= BUTTON_TOP
                && y < BUTTON_TOP + BUTTON_HEIGHT;
    }

    private void renderBar(
            GuiGraphicsExtractor graphics,
            int barY,
            OptionalDouble fraction,
            long visibleTimeMs) {
        int barWidth = WIDTH - TEXT_X * 2;
        graphics.fill(TEXT_X, barY, TEXT_X + barWidth, barY + 3, BAR_BACKGROUND);
        if (fraction.isPresent()) {
            int filled = Math.max(2, (int) Math.round(barWidth * fraction.orElseThrow()));
            graphics.fill(TEXT_X, barY, TEXT_X + Math.min(barWidth, filled), barY + 3, BAR_PROGRESS);
            return;
        }
        int segment = barWidth / 4;
        int travel = barWidth - segment;
        long period = 1_200;
        double phase = (visibleTimeMs % period) / (double) period;
        double position = phase < 0.5 ? phase * 2 : (1 - phase) * 2;
        int offset = (int) Math.round(travel * position);
        graphics.fill(TEXT_X + offset, barY, TEXT_X + offset + segment, barY + 3, BAR_PROGRESS);
    }

    @Override
    public int width() {
        return WIDTH;
    }

    @Override
    public int height() {
        return height(state.get());
    }

    private int height(State current) {
        return TEXT_TOP + rows(current) * LINE_HEIGHT
                + (current.phase() == Phase.FINISHED ? BOTTOM_MARGIN : BAR_SPACE);
    }

    private int rows(State current) {
        return Math.max(MIN_ROWS, linesFor(current.message()).size());
    }

    private int slots(State current) {
        return Mth.positiveCeilDiv(height(current), SLOT_HEIGHT);
    }

    private List<FormattedCharSequence> linesFor(Component message) {
        if (!message.equals(renderedMessage)) {
            List<FormattedCharSequence> split = font.split(message, WIDTH - TEXT_X * 2);
            renderedLines = split.subList(0, Math.min(MAX_ROWS, split.size()));
            renderedMessage = message;
        }
        return renderedLines;
    }

    private enum Phase {
        RUNNING,
        CANCELLABLE,
        CANCELLING,
        FINISHED
    }

    private record State(Component message, int color, OptionalDouble fraction, Phase phase) {
    }
}
