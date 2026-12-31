package dev.ishaanko.worldarchive.gametest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;

/** Takes a picture of the shown screen in each window size, and fails when its widgets do not fit there. */
final class ScreenCheck {
    private static final String MOD_PACKAGE = "dev/ishaanko/worldarchive";
    private final ClientGameTestContext game;
    private final Set<String> seen = new TreeSet<>();
    private final List<String> misfits = new ArrayList<>();

    ScreenCheck(ClientGameTestContext game) {
        this.game = game;
    }

    enum Size {
        /** The window as the game opens it: 427x240 GUI pixels. */
        NORMAL(854, 480, 0),
        /** The highest GUI scale that a small window allows: 320x240 GUI pixels, the least that the game supports. */
        SMALL(640, 480, 6),
        /** The lowest GUI scale: 854x480 GUI pixels. */
        ROOMY(854, 480, 1),
        /** Less than the game supports. Only the settings screen has a layout for it, with its tabs in sections. */
        TINY(300, 220, 1);

        private final int width;
        private final int height;
        private final int guiScale;

        Size(int width, int height, int guiScale) {
            this.width = width;
            this.height = height;
            this.guiScale = guiScale;
        }
    }

    void look(String name) {
        // Away from every widget, so that no tooltip covers the picture.
        game.getInput().setCursorPos(0, 0);
        for (Size size : List.of(Size.NORMAL, Size.SMALL, Size.ROOMY)) {
            resize(size);
            lookOnce(name + "-" + size.name().toLowerCase(Locale.ROOT));
        }
        resize(Size.NORMAL);
    }

    void lookOnce(String name) {
        game.runOnClient(minecraft -> {
            Screen screen = minecraft.gui.screen();
            seen.add(screen.getClass().getName());
            problems(Player.widgets(minecraft).toList(), screen.width, screen.height)
                    .forEach(problem -> misfits.add(name + ": " + problem));
        });
        game.takeScreenshot(name);
    }

    // Two ticks: the buttons that WorldArchive adds to the screens of the game follow its layout one tick later.
    void resize(Size size) {
        game.runOnClient(minecraft -> minecraft.options.guiScale().set(size.guiScale));
        game.getInput().resizeWindow(size.width, size.height);
        game.waitTicks(2);
    }

    private static List<String> problems(List<AbstractWidget> widgets, int width, int height) {
        List<String> problems = new ArrayList<>();
        for (int index = 0; index < widgets.size(); index++) {
            AbstractWidget widget = widgets.get(index);
            ScreenRectangle area = drawnArea(widget);
            if (area.left() < 0 || area.top() < 0 || area.right() > width || area.bottom() > height) {
                problems.add("outside " + width + "x" + height + ": " + Player.describe(widget));
            }
            for (AbstractWidget other : widgets.subList(index + 1, widgets.size())) {
                if (area.overlaps(drawnArea(other))) {
                    problems.add("overlap: " + Player.describe(widget) + " and " + Player.describe(other));
                }
            }
        }
        return problems;
    }

    // The game draws one line in the middle of the height of a text widget, which is often taller than the line.
    private static ScreenRectangle drawnArea(AbstractWidget widget) {
        if (widget instanceof StringWidget text) {
            Font font = Minecraft.getInstance().font;
            int width = Math.min(text.getWidth(), font.width(text.getMessage()));
            return new ScreenRectangle(text.getX(), text.getY() + (text.getHeight() - font.lineHeight) / 2,
                    width, font.lineHeight);
        }
        return widget.getRectangle();
    }

    /** A new screen fails here until a flow looks at it. */
    void requireEveryScreenSeenAndFitting() {
        List<String> problems = new ArrayList<>(misfits);
        modScreens().stream().filter(screen -> !seen.contains(screen))
                .forEach(screen -> problems.add("no flow looks at " + screen));
        if (!problems.isEmpty()) {
            throw new AssertionError("Problems with the screens:\n" + String.join("\n", problems));
        }
    }

    private static List<String> modScreens() {
        List<String> screens = new ArrayList<>();
        for (Path root : FabricLoader.getInstance().getModContainer("worldarchive").orElseThrow().getRootPaths()) {
            Path mod = root.resolve(MOD_PACKAGE);
            if (!Files.isDirectory(mod)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(mod)) {
                files.map(file -> root.relativize(file).toString())
                        .filter(file -> file.endsWith("Screen.class"))
                        .map(file -> file.replace(".class", "").replace('/', '.').replace('\\', '.'))
                        .filter(ScreenCheck::isScreen)
                        .forEach(screens::add);
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }
        return screens;
    }

    private static boolean isScreen(String className) {
        try {
            Class<?> type = Class.forName(className, false, ScreenCheck.class.getClassLoader());
            return Screen.class.isAssignableFrom(type) && !Modifier.isAbstract(type.getModifiers());
        } catch (ClassNotFoundException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
