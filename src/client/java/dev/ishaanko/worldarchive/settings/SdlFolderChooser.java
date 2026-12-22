package dev.ishaanko.worldarchive.settings;

import dev.ishaanko.worldarchive.ui.model.FolderSelectionResult;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDLDialog;
import org.lwjgl.sdl.SDLError;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDL_DialogFileCallback;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// SDL opens the dialog only from the main thread and may call back on any thread, even inside the opening call.
final class SdlFolderChooser {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final String PICKER_FAILED = "The native folder picker failed; type an absolute path instead";

    private SdlFolderChooser() {
    }

    static CompletableFuture<FolderSelectionResult> chooseFolder(String title, Optional<Path> initialDirectory) {
        CompletableFuture<FolderSelectionResult> completion = new CompletableFuture<>();
        Minecraft.getInstance().schedule(() -> {
            if (!completion.isDone()) {
                show(title, initialDirectory, completion);
            }
        });
        return completion;
    }

    private static void show(
            String title,
            Optional<Path> initialDirectory,
            CompletableFuture<FolderSelectionResult> completion) {
        DialogCallback callback = new DialogCallback(completion);
        try {
            int properties = SDLProperties.SDL_CreateProperties();
            try {
                SDLProperties.SDL_SetStringProperty(properties, SDLDialog.SDL_PROP_FILE_DIALOG_TITLE_STRING, title);
                SDLProperties.SDL_SetPointerProperty(
                        properties,
                        SDLDialog.SDL_PROP_FILE_DIALOG_WINDOW_POINTER,
                        Minecraft.getInstance().getWindow().handle());
                initialDirectory.ifPresent(directory -> SDLProperties.SDL_SetStringProperty(
                        properties,
                        SDLDialog.SDL_PROP_FILE_DIALOG_LOCATION_STRING,
                        directory.toAbsolutePath().toString()));
                SDLDialog.SDL_ShowFileDialogWithProperties(
                        SDLDialog.SDL_FILEDIALOG_OPENFOLDER, callback, MemoryUtil.NULL, properties);
            } finally {
                SDLProperties.SDL_DestroyProperties(properties);
            }
        } catch (LinkageError exception) {
            callback.free();
            completion.complete(new FolderSelectionResult.Failed(
                    "Native folder selection is unavailable; type an absolute path instead"));
        } catch (RuntimeException exception) {
            callback.free();
            LOGGER.warn("The SDL folder picker could not be opened", exception);
            completion.complete(new FolderSelectionResult.Failed(PICKER_FAILED));
        }
    }

    // The free is queued, so it runs only after this invocation has returned.
    private static final class DialogCallback extends SDL_DialogFileCallback {
        private final CompletableFuture<FolderSelectionResult> completion;

        private DialogCallback(CompletableFuture<FolderSelectionResult> completion) {
            this.completion = completion;
        }

        @Override
        public void invoke(long userdata, long fileList, int filter) {
            try {
                completion.complete(read(fileList));
            } finally {
                Minecraft.getInstance().schedule(this::free);
            }
        }
    }

    // NULL means failure, an empty list means the player cancelled.
    private static FolderSelectionResult read(long fileList) {
        if (fileList == MemoryUtil.NULL) {
            LOGGER.warn("The SDL folder picker failed: {}", SDLError.SDL_GetError());
            return new FolderSelectionResult.Failed(PICKER_FAILED);
        }
        long first = MemoryUtil.memGetAddress(fileList);
        if (first == MemoryUtil.NULL) {
            return new FolderSelectionResult.Cancelled();
        }
        try {
            return new FolderSelectionResult.Selected(Path.of(MemoryUtil.memUTF8(first)));
        } catch (InvalidPathException exception) {
            return new FolderSelectionResult.Failed("The selected folder path is invalid");
        }
    }
}
