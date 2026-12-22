package dev.ishaanko.worldarchive.ui;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

// An outcome whose screen is gone goes to release, so a held plan or preview is given back.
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
