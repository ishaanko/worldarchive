package dev.ishaanko.worldarchive.settings;

import dev.ishaanko.worldarchive.config.DefaultDestinations;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldArchiveConfigStore;
import dev.ishaanko.worldarchive.config.WorldIdentityStore;
import dev.ishaanko.worldarchive.storage.git.SystemGitCommandRunner;
import dev.ishaanko.worldarchive.ui.model.FolderSelectionResult;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

public final class ClientSettingsAccess {
    private static final long HEALTH_DEBOUNCE_MILLIS = 250L;
    private static final ExecutorService SETTINGS_EXECUTOR = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "WorldArchive settings");
        thread.setDaemon(true);
        return thread;
    });

    private static final ScheduledExecutorService HEALTH_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "WorldArchive settings health");
                thread.setDaemon(true);
                return thread;
            });

    private static final AtomicBoolean SHUT_DOWN = new AtomicBoolean();
    private static volatile SettingsService service;
    private static volatile Path gameDirectory;
    private static volatile CompletionStage<WorldArchiveConfig> ready;

    private ClientSettingsAccess() {
    }

    public static synchronized void initialize() {
        if (service != null) {
            return;
        }
        Path game = Minecraft.getInstance().gameDirectory.toPath().toAbsolutePath().normalize();
        Path configFile = FabricLoader.getInstance().getConfigDir().resolve("worldarchive.json");
        gameDirectory = game;
        service = new SettingsService(
                new WorldArchiveConfigStore(configFile, new DefaultDestinations(game.resolve("worldarchive"))),
                game.resolve("saves"),
                new WorldIdentityStore(),
                SETTINGS_EXECUTOR,
                Clock.systemUTC());
        ready = service.load();
    }

    public static SettingsService service() {
        initialize();
        return service;
    }

    // Fails when the settings file cannot be read; backups then wait until it is fixed or reset.
    public static CompletionStage<WorldArchiveConfig> ready() {
        initialize();
        return ready;
    }

    public static Screen createScreen(Screen parent) {
        initialize();
        return new WorldArchiveSettingsScreen(
                parent, service, new SettingsHealthProbe(gameDirectory, new SystemGitCommandRunner()));
    }

    // Cancelling the result only ignores the choice; the dialog stays open.
    public static CompletableFuture<FolderSelectionResult> pickFolder(String title, Optional<Path> initialDirectory) {
        return SdlFolderChooser.chooseFolder(title, initialDirectory);
    }

    // Debounced; cancelling the result stops the probe, and every failure completes it.
    static CompletableFuture<SettingsHealthSnapshot> probeHealth(
            SettingsHealthProbe probe,
            SettingsHealthProbe.Request request) {
        CompletableFuture<SettingsHealthSnapshot> result = new CompletableFuture<>();
        ScheduledFuture<?> task = HEALTH_EXECUTOR.schedule(() -> {
            try {
                result.complete(probe.probe(request));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                result.cancel(false);
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        }, HEALTH_DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS);
        result.whenComplete((_, _) -> {
            if (result.isCancelled()) {
                task.cancel(true);
            }
        });
        return result;
    }

    // Lets saving settings finish for a few seconds.
    public static void shutdown() {
        if (!SHUT_DOWN.compareAndSet(false, true)) {
            return;
        }
        HEALTH_EXECUTOR.shutdownNow();
        SETTINGS_EXECUTOR.shutdown();
        try {
            if (!SETTINGS_EXECUTOR.awaitTermination(5, TimeUnit.SECONDS)) {
                SETTINGS_EXECUTOR.shutdownNow();
            }
        } catch (InterruptedException exception) {
            SETTINGS_EXECUTOR.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
