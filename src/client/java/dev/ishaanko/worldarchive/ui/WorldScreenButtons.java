package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.BackupWorldSelection;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.function.BiFunction;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** The WorldArchive buttons on a vanilla world screen, which act on the world picked there. Render thread only. */
abstract class WorldScreenButtons<S extends Screen> {
    protected final Minecraft minecraft;
    protected final S screen;
    protected final BackupClientFacade facade;
    private final String noWorldKey;
    private final ScreenCalls calls;
    private boolean layoutPending;
    /** The picked world's identity; null until it is resolved. */
    protected BackupWorldContext world;

    WorldScreenButtons(Minecraft minecraft, S screen, BackupClientFacade facade, String noWorldKey) {
        this.minecraft = minecraft;
        this.screen = screen;
        this.facade = facade;
        this.noWorldKey = noWorldKey;
        calls = new ScreenCalls(screen);
    }

    // Vanilla keeps a screen's widgets when it shows it again, so each screen keeps its buttons across inits.
    static <S extends Screen> void register(Class<S> type, BiFunction<Minecraft, S, WorldScreenButtons<S>> create) {
        Map<S, WeakReference<WorldScreenButtons<S>>> screens = new WeakHashMap<>();
        ScreenEvents.AFTER_INIT.register((minecraft, screen, width, height) -> {
            if (!type.isInstance(screen)) {
                return;
            }
            S typed = type.cast(screen);
            WeakReference<WorldScreenButtons<S>> reference = screens.get(typed);
            WorldScreenButtons<S> buttons = reference == null ? null : reference.get();
            if (buttons == null) {
                buttons = create.apply(minecraft, typed);
                screens.put(typed, new WeakReference<>(buttons));
            }
            buttons.init(width, height);
        });
    }

    private void init(int width, int height) {
        world = null;
        calls.dropPending();
        layoutPending = true;
        ScreenEvents.afterTick(screen).register(_ -> afterTick());
        install(width, height);
    }

    // Vanilla may lay its buttons out after the init hook; follow it once, one tick later.
    private void afterTick() {
        if (layoutPending) {
            layoutPending = false;
            layout();
        }
        tick();
    }

    abstract void install(int width, int height);

    abstract void layout();

    abstract void enable(BackupWorldContext context);

    abstract void disable(Component reason);

    void tick() {
    }

    /** Resolves the picked world's identity; the answer for an earlier pick is dropped. */
    final void pick(Optional<BackupWorldSelection> selection) {
        world = null;
        calls.dropPending();
        if (selection.isEmpty()) {
            disable(Component.translatable(noWorldKey));
            return;
        }
        BackupWorldSelection picked = selection.get();
        disable(Component.translatable("screen.worldarchive.select_world.loading"));
        calls.start(() -> facade.resolveWorld(picked), resolved -> {
            if (resolved.matches(picked)) {
                world = resolved;
                enable(resolved);
            } else {
                disable(Component.translatable("screen.worldarchive.select_world.mismatch"));
            }
        }, failure -> disable(Component.literal(FailureMessages.text(failure))));
    }

    final void openBrowser() {
        if (world == null) {
            disable(Component.translatable(noWorldKey));
            return;
        }
        minecraft.setScreenAndShow(new BackupBrowserScreen(screen, world, facade));
    }
}
