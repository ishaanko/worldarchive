package dev.ishaanko.worldarchive.ui;

import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.FriendsButton;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/** Adds the WorldArchive shortcut at the right end of the square-icon row on the title and pause screens. */
public final class IconRowBackupIntegration {
    private static final int SIZE = 20;
    private static final Identifier SPRITE = Identifier.fromNamespaceAndPath("worldarchive", "world_backups");

    private IconRowBackupIntegration() {
    }

    /** {@code openLiveWorld} opens the loaded world's backups over a screen and reports whether it did. */
    public static void register(BackupClientFacade facade, Predicate<Screen> openLiveWorld) {
        ScreenEvents.AFTER_INIT.register((minecraft, screen, width, height) -> {
            if (screen instanceof TitleScreen) {
                install(screen, width, () -> minecraft.setScreenAndShow(new BackupWorldsScreen(screen, facade)));
            } else if (screen instanceof PauseScreen && minecraft.hasSingleplayerServer()) {
                install(screen, width, () -> {
                    if (!openLiveWorld.test(screen)) {
                        minecraft.setScreenAndShow(new BackupWorldsScreen(screen, facade));
                    }
                });
            }
        });
    }

    private static void install(Screen screen, int width, Runnable action) {
        List<Button> iconRow = iconRow(screen);
        if (iconRow.isEmpty()) {
            // No icon row to join; stay out rather than guess a spot.
            return;
        }
        int size = Math.max(SIZE, iconRow.getFirst().getHeight());
        Component name = Component.translatable("screen.worldarchive.backups_button");
        SpriteIconButton backups = SpriteIconButton.builder(name, _ -> action.run(), true)
                .size(size, size)
                .sprite(SPRITE, Math.min(16, size - 4), Math.min(16, size - 4))
                .tooltip(name)
                .build();
        backups.setRectangle(size, size, 0, iconRow.getFirst().getY());
        Screens.getWidgets(screen).add(backups);
        Button last = iconRow.getLast();
        int centerX = (iconRow.getFirst().getX() + last.getX() + last.getWidth()) / 2;
        layoutRow(screen, backups, centerX, width);
        // Other mods may add or move icons after this hook ran; laying out every tick keeps the shortcut last.
        ScreenEvents.afterTick(screen).register(current -> layoutRow(current, backups, centerX, width));
    }

    /** Puts the shortcut after the other icons on its row and recenters only that row. */
    private static void layoutRow(Screen screen, Button backups, int centerX, int screenWidth) {
        int y = backups.getY();
        List<Button> row = Stream.concat(
                        squareIcons(screen)
                                .filter(button -> button != backups && button.getY() == y)
                                .sorted(Comparator.comparingInt(Button::getX)),
                        Stream.of(backups))
                .toList();
        int totalWidth = row.stream().mapToInt(Button::getWidth).sum() + Widgets.GAP * (row.size() - 1);
        int maximumX = Math.max(Widgets.GAP, screenWidth - totalWidth - Widgets.GAP);
        int x = Math.clamp(centerX - totalWidth / 2, Widgets.GAP, maximumX);
        for (Button button : row) {
            button.setPosition(x, y);
            x += button.getWidth() + Widgets.GAP;
        }
    }

    /** The row with the Friends button, or else the widest one; any mod's square button counts. */
    private static List<Button> iconRow(Screen screen) {
        return squareIcons(screen)
                .collect(Collectors.groupingBy(Button::getY))
                .values().stream()
                .max(Comparator
                        .<List<Button>, Boolean>comparing(
                                row -> row.stream().anyMatch(FriendsButton.class::isInstance))
                        .thenComparingInt(List::size)
                        .thenComparingInt(row -> row.getFirst().getY()))
                .map(row -> row.stream().sorted(Comparator.comparingInt(Button::getX)).toList())
                .orElse(List.of());
    }

    private static Stream<Button> squareIcons(Screen screen) {
        return Screens.getWidgets(screen).stream()
                .filter(Button.class::isInstance)
                .map(Button.class::cast)
                .filter(button -> button.getWidth() == button.getHeight()
                        && button.getWidth() >= 16
                        && button.getWidth() <= 32);
    }
}
