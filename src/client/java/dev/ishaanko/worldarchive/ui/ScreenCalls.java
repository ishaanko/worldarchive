package dev.ishaanko.worldarchive.ui;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/**
 * Hands each facade outcome to the screen on the render thread, and drops it when the screen is no longer showing or
 * {@link #dropPending} was called meanwhile. A dropped result goes to the release action, so a held plan or preview can
 * be given back. An outcome never arrives before {@code start} returns.
 */
final class ScreenCalls {
    private final Screen screen;
    /** Render thread only. */
    private long generation;

    ScreenCalls(Screen screen) {
        this.screen = screen;
    }

    void dropPending() {
        generation++;
    }

    <T> CompletionStage<T> start(
            Supplier<? extends CompletionStage<T>> call, Consumer<? super T> succeeded, Consumer<Throwable> failed) {
        return start(call, succeeded, failed, _ -> {
        });
    }

    <T> CompletionStage<T> start(
            Supplier<? extends CompletionStage<T>> call,
            Consumer<? super T> succeeded,
            Consumer<Throwable> failed,
            Consumer<? super T> release) {
        long started = generation;
        Minecraft minecraft = Minecraft.getInstance();
        CompletionStage<T> stage;
        try {
            stage = call.get();
        } catch (RuntimeException exception) {
            stage = CompletableFuture.failedFuture(exception);
        }
        stage.whenComplete((value, failure) -> minecraft.schedule(() -> {
            if (started != generation || minecraft.gui.screen() != screen) {
                if (failure == null) {
                    release.accept(value);
                }
            } else if (failure == null) {
                succeeded.accept(value);
            } else {
                failed.accept(failure);
            }
        }));
        return stage;
    }
}
