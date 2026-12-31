package dev.ishaanko.worldarchive.gametest;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.gametest.v1.TestInput;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Uses the game like a player: finds things by the text on them, and clicks and types with the mouse and keyboard. */
final class Player {
    // Ticks of 50 ms or more. A backup, a restore and a world that opens all have to fit on a slow CI computer.
    private static final int PATIENCE = 2 * 60 * 20;
    final ClientGameTestContext game;
    private final TestInput input;

    Player(ClientGameTestContext game) {
        this.game = game;
        input = game.getInput();
    }

    static String text(String key, Object... arguments) {
        return Component.translatable(key, arguments).getString();
    }

    void waitFor(String what, Predicate<Minecraft> condition) {
        try {
            game.waitFor(condition, PATIENCE);
        } catch (AssertionError timeout) {
            throw new AssertionError("Waited in vain for " + what + " on this screen:\n" + describeScreen());
        }
    }

    void waitForTitle(String title) {
        waitFor("the screen \"" + title + "\"", minecraft -> minecraft.gui.screen() != null
                && minecraft.gui.screen().getTitle().getString().equals(title));
    }

    void waitForText(String text) {
        waitFor("the text \"" + text + "\"", minecraft -> widgets(minecraft)
                .anyMatch(widget -> widget.getMessage().getString().contains(text)));
    }

    /** Waits until exactly this many things on the screen have the text. */
    void waitForCount(int count, String text) {
        waitFor(count + " times the text \"" + text + "\"", minecraft -> widgets(minecraft)
                .filter(widget -> widget.getMessage().getString().contains(text)).count() == count);
    }

    /** Clicks the button with exactly this text, as soon as it is there and active. */
    void click(String label) {
        clickButton("\"" + label + "\"", button -> button.getMessage().getString().equals(label));
    }

    void clickContaining(String part) {
        clickButton("\"..." + part + "...\"", button -> button.getMessage().getString().contains(part));
    }

    private void clickButton(String name, Predicate<AbstractButton> wanted) {
        waitFor("the button " + name, minecraft -> buttons(minecraft).anyMatch(wanted));
        clickAt(game.computeOnClient(minecraft ->
                centerOf(buttons(minecraft).filter(wanted).findFirst().orElseThrow())));
    }

    /** Clicks the entry of a list that a screen reader reads as exactly this name. */
    void clickListEntry(String name) {
        waitFor("the list entry \"" + name + "\"", minecraft -> listEntries(minecraft, name).findAny().isPresent());
        clickAt(game.computeOnClient(minecraft -> centerOf(listEntries(minecraft, name).findFirst().orElseThrow())));
    }

    private static Stream<ObjectSelectionList.Entry<?>> listEntries(Minecraft minecraft, String name) {
        Screen screen = minecraft.gui.screen();
        return screen == null ? Stream.empty() : screen.children().stream()
                .filter(ObjectSelectionList.class::isInstance)
                .flatMap(list -> ((ObjectSelectionList<?>) list).children().stream())
                .filter(entry -> entry.getNarration().getString().equals(name))
                .map(entry -> entry);
    }

    /** Replaces the text of the nth field from the top left, all in one tick, before the screen can change. */
    void fill(int field, String text) {
        waitFor("text field " + field, minecraft -> fields(minecraft).size() > field);
        moveTo(game.computeOnClient(minecraft -> centerOf(fields(minecraft).get(field))));
        input.holdMouse(InputConstants.MOUSE_BUTTON_LEFT);
        input.releaseMouse(InputConstants.MOUSE_BUTTON_LEFT);
        int length = game.computeOnClient(minecraft -> fields(minecraft).get(field).getValue().length());
        input.holdKey(InputConstants.KEY_END);
        input.releaseKey(InputConstants.KEY_END);
        for (int index = 0; index < length; index++) {
            input.holdKey(InputConstants.KEY_BACKSPACE);
            input.releaseKey(InputConstants.KEY_BACKSPACE);
        }
        input.typeChars(text);
        waitFor("the typed text", minecraft -> fields(minecraft).get(field).getValue().equals(text));
    }

    void press(int key) {
        input.pressKey(key);
    }

    void clickAt(Point point) {
        moveTo(point);
        input.pressMouse(InputConstants.MOUSE_BUTTON_LEFT);
    }

    private void moveTo(Point point) {
        int scale = game.computeOnClient(minecraft -> minecraft.getWindow().getGuiScale());
        input.setCursorPos(point.x() * scale, point.y() * scale);
    }

    static Point centerOf(LayoutElement element) {
        return new Point(element.getX() + element.getWidth() / 2.0, element.getY() + element.getHeight() / 2.0);
    }

    static Stream<AbstractWidget> widgets(Minecraft minecraft) {
        Screen screen = minecraft.gui.screen();
        return screen == null ? Stream.empty() : Screens.getWidgets(screen).stream().filter(AbstractWidget::isVisible);
    }

    private static Stream<AbstractButton> buttons(Minecraft minecraft) {
        return widgets(minecraft).filter(AbstractButton.class::isInstance).map(AbstractButton.class::cast)
                .filter(button -> button.active);
    }

    private static List<EditBox> fields(Minecraft minecraft) {
        return widgets(minecraft).filter(EditBox.class::isInstance).map(EditBox.class::cast)
                .filter(field -> field.active).toList();
    }

    String describeScreen() {
        return game.computeOnClient(minecraft -> minecraft.gui.screen() == null
                ? "no screen"
                : minecraft.gui.screen().getClass().getSimpleName() + " " + minecraft.gui.screen().width + "x"
                        + minecraft.gui.screen().height + widgets(minecraft).map(Player::describe)
                                .collect(Collectors.joining("\n  ", "\n  ", "")));
    }

    static String describe(AbstractWidget widget) {
        return "%s \"%s\" at %d,%d size %dx%d%s".formatted(widget.getClass().getSimpleName(),
                widget.getMessage().getString().replace("\n", " / "), widget.getX(), widget.getY(), widget.getWidth(),
                widget.getHeight(), widget.active ? "" : " (off)");
    }

    record Point(double x, double y) {
    }
}
