package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.SafeText;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.network.chat.Component;
import org.lwjgl.sdl.SDLMouse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class RuntimeBackgroundBackupMonitor implements BackgroundReports {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private final Minecraft minecraft;
    private final RuntimeNoticeStore notices;
    private final BooleanSupplier closing;

    private final Set<BackupProgressToast> cancellable = ConcurrentHashMap.newKeySet();
    private final CompletableFuture<Void> firstScreen = new CompletableFuture<>();
    private boolean leftPressed;

    RuntimeBackgroundBackupMonitor(Minecraft minecraft, RuntimeNoticeStore notices, BooleanSupplier closing) {
        this.minecraft = minecraft;
        this.notices = notices;
        this.closing = closing;
    }

    void register() {
        // Toasts get no input of their own, so a click on a Cancel button is consumed here.
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            ScreenMouseEvents.allowMouseClick(screen).register((ignoredScreen, event) -> {
                if (!event.isLeftMouse()) {
                    return true;
                }
                leftPressed = true;
                return !clickToast(event.x(), event.y());
            });
            leftPressed = true;
            ScreenEvents.afterExtract(screen).register((ignoredScreen, graphics) -> clickWithoutEvents());
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (minecraft.gui.overlay() == null && minecraft.gui.screen() != null) {
                firstScreen.complete(null);
            }
        });
    }

    /** Completed on the render thread, when a toast can be seen for the first time. */
    CompletableFuture<Void> firstScreen() {
        return firstScreen;
    }

    @Override
    public ExitReport exitStarted(Notice notice, Runnable cancel) {
        ExitToast report = new ExitToast(notice, cancel);
        onRenderThread(report::show);
        return report;
    }

    @Override
    public void exitNotMade(Notice notice) {
        if (closing.getAsBoolean()) {
            keep(notice);
        } else {
            onRenderThread(() -> showOutcome(null, notice));
        }
    }

    @Override
    public void scheduledWarning(Notice notice) {
        onRenderThread(() -> minecraft.gui.chatListener().handleSystemMessage(
                Component.translatable("screen.worldarchive.notice.chat", text(notice)).withStyle(ChatFormatting.YELLOW),
                false));
    }

    void keep(Notice notice) {
        try {
            notices.keep(notice);
        } catch (IOException failure) {
            LOGGER.warn("A notice for the next start could not be kept: {}",
                    SafeText.from(failure, "no reason was given", 300));
        }
    }

    static Component text(Notice notice) {
        return Component.translatable(notice.key(), notice.arguments().toArray());
    }

    // RenderSystem.pumpEvents discards mouse events. The game calls it while a world loads or closes, and so does our
    // quit screen, so ask the mouse itself for a press that never came as an event.
    private void clickWithoutEvents() {
        boolean pressed = (SDLMouse.SDL_GetMouseState(null, null) & SDLMouse.SDL_BUTTON_LMASK) != 0;
        if (pressed && !leftPressed) {
            MouseHandler mouse = minecraft.mouseHandler;
            mouse.resyncMousePosition();
            clickToast(mouse.getScaledXPos(minecraft.getWindow()), mouse.getScaledYPos(minecraft.getWindow()));
        }
        leftPressed = pressed;
    }

    private boolean clickToast(double mouseX, double mouseY) {
        for (BackupProgressToast toast : cancellable) {
            if (shown(toast) && toast.mouseClicked(mouseX, mouseY)) {
                return true;
            }
        }
        return false;
    }

    /** The quit could not know whether the backup it cut off can be finished; this start does. */
    void showKeptNotice(boolean finishesLastExit) {
        onRenderThread(() -> {
            try {
                notices.showKept(notice -> {
                    if (!finishesLastExit || !notice.equals(BackgroundNotices.exitInterrupted())) {
                        showOutcome(null, notice);
                    }
                });
            } catch (IOException failure) {
                LOGGER.warn("The notice kept from the last session could not be read: {}",
                        SafeText.from(failure, "no reason was given", 300));
            }
        });
    }

    // A toast that is too small for the outcome, or that the manager dropped when the player left a world, is replaced.
    private void showOutcome(BackupProgressToast toast, Notice notice) {
        Component text = text(notice);
        if (toast != null) {
            cancellable.remove(toast);
            if (shown(toast) && toast.finish(text, notice.severity())) {
                return;
            }
        }
        BackupProgressToast outcome = new BackupProgressToast(minecraft, text);
        outcome.finish(text, notice.severity());
        minecraft.gui.toastManager().addToast(outcome);
    }

    private boolean shown(BackupProgressToast toast) {
        return minecraft.gui.toastManager().getToast(BackupProgressToast.class, toast) == toast;
    }

    private void onRenderThread(Runnable task) {
        if (!closing.getAsBoolean()) {
            minecraft.execute(() -> {
                if (!closing.getAsBoolean()) {
                    task.run();
                }
            });
        }
    }

    // Progress may arrive before the render thread made the toast.
    private final class ExitToast implements ExitReport {
        private final Notice started;
        private final Runnable cancel;
        private volatile BackupProgressToast toast;

        private ExitToast(Notice started, Runnable cancel) {
            this.started = started;
            this.cancel = cancel;
        }

        private void show() {
            BackupProgressToast created = new BackupProgressToast(minecraft, text(started), cancel);
            toast = created;
            cancellable.add(created);
            minecraft.gui.toastManager().addToast(created);
        }

        @Override
        public void onProgress(OperationProgress progress) {
            BackupProgressToast current = toast;
            if (current != null) {
                current.progress(progress);
            }
        }

        @Override
        public void finished(Notice notice) {
            if (closing.getAsBoolean()) {
                if (notice.severity() != Notice.Severity.SUCCESS) {
                    keep(notice);
                }
                return;
            }
            onRenderThread(() -> showOutcome(toast, notice));
        }
    }
}
