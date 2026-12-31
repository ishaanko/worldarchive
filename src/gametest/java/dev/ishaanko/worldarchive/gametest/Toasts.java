package dev.ishaanko.worldarchive.gametest;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.network.chat.Component;

/** Reads the backup messages that are fully in view at the top right. The game has no way to ask for them. */
final class Toasts {
    private Toasts() {
    }

    static List<String> texts(Minecraft minecraft) {
        return inView(minecraft).stream()
                .map(toast -> ((Component) read(state(toast), "message")).getString())
                .toList();
    }

    static Optional<Player.Point> cancelButton(Minecraft minecraft) {
        return inView(minecraft).stream()
                .filter(toast -> read(state(toast), "phase").toString().equals("CANCELLABLE"))
                .map(toast -> {
                    double left = (float) read(toast, "left") + (int) read(toast, "buttonLeft");
                    return new Player.Point(
                            left + (int) read(toast, "buttonWidth") / 2.0, (float) read(toast, "top") + 10);
                })
                .findFirst();
    }

    private static List<Object> inView(Minecraft minecraft) {
        return ((List<?>) read(ToastManager.class, minecraft.gui.toastManager(), "visibleToasts")).stream()
                .filter(shown -> (float) read(shown, "visiblePortion") == 1)
                .map(shown -> read(shown, "toast"))
                .filter(toast -> toast.getClass().getSimpleName().equals("BackupProgressToast"))
                .toList();
    }

    private static Object state(Object toast) {
        return ((AtomicReference<?>) read(toast, "state")).get();
    }

    private static Object read(Object owner, String field) {
        return read(owner.getClass(), owner, field);
    }

    private static Object read(Class<?> type, Object owner, String name) {
        try {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(owner);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
