package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.importing.BackupImportService;
import dev.ishaanko.worldarchive.importing.ImportPreview;
import dev.ishaanko.worldarchive.ui.model.FolderSelectionResult;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BackupImportScreen extends ColumnScreen {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");

    private final BackupClientFacade facade;
    private final BackupImportService imports;
    private final ScreenCalls calls = new ScreenCalls(this);
    private String remote = "";
    private Component status = defaultStatus();
    private boolean busy;
    private CompletableFuture<FolderSelectionResult> picker;

    public BackupImportScreen(Screen parent, BackupClientFacade facade) {
        super(Component.translatable("screen.worldarchive.import.title"), parent, 240, 430, 24);
        this.facade = facade;
        imports = facade.importService();
    }

    @Override
    protected void init() {
        addTitle(12);
        addLine(Component.translatable("screen.worldarchive.import.from_repository"), 34, 14);
        Component address = Component.translatable("screen.worldarchive.import.repository_address");
        addLine(address, 48, 14);
        EditBox remoteBox = new EditBox(font, left(), 62, contentWidth(), 20, address);
        remoteBox.setMaxLength(2048);
        remoteBox.setValue(remote);
        remoteBox.active = !busy;
        addRenderableWidget(remoteBox);
        Button findInRepository = addButton(
                Component.translatable("screen.worldarchive.import.find_in_repository"), left(), 86,
                contentWidth(), () -> preview(
                        () -> imports.previewGit(remote),
                        Component.translatable("screen.worldarchive.import.checking")));
        findInRepository.active = !busy && !remote.isBlank();
        remoteBox.setResponder(value -> {
            remote = value;
            findInRepository.active = !value.isBlank();
        });
        addLine(Component.translatable("screen.worldarchive.import.from_folder"), 114, 14);
        addButton(Component.translatable("screen.worldarchive.import.choose_folder"), left(), 128,
                contentWidth(), this::chooseZipFolder).active = !busy;
        addLine(Component.translatable("screen.worldarchive.import.from_stored"), 156, 14);
        addButton(Component.translatable("screen.worldarchive.import.find_stored"), left(), 170,
                contentWidth(), () -> preview(
                        imports::previewLocal,
                        Component.translatable("screen.worldarchive.import.looking_stored")))
                .active = !busy;
        addText(status, 192, Math.max(2, (height - 28 - 192) / font.lineHeight));
        addButton(CommonComponents.GUI_BACK, left() + (contentWidth() - 120) / 2, height - 28, 120, this::onClose)
                .active = !busy;
    }

    private void chooseZipFolder() {
        showStatus(true, Component.translatable("screen.worldarchive.import.picker_waiting")
                .withStyle(ChatFormatting.GRAY));
        CompletableFuture<FolderSelectionResult> request = facade.pickFolder(
                Component.translatable("screen.worldarchive.import.picker_title").getString());
        picker = request;
        calls.start(() -> request, result -> {
            picker = null;
            switch (result) {
                case FolderSelectionResult.Selected selected -> preview(
                        () -> imports.previewZip(selected.path()),
                        Component.translatable("screen.worldarchive.import.checking"));
                case FolderSelectionResult.Cancelled _ -> showStatus(false,
                        Component.translatable("screen.worldarchive.import.no_folder").withStyle(ChatFormatting.GRAY));
                case FolderSelectionResult.Failed failed -> showStatus(false,
                        Component.literal(failed.message()).withStyle(ChatFormatting.RED));
            }
        }, failure -> {
            picker = null;
            LOGGER.warn("The backup folder picker failed: {}", FailureMessages.text(failure));
            showStatus(false, Component.translatable("screen.worldarchive.import.picker_failed")
                    .withStyle(ChatFormatting.RED));
        });
    }

    // A preview that arrives after the player left is discarded, so the service releases what it holds for it.
    private void preview(Supplier<CompletionStage<ImportPreview>> operation, Component waiting) {
        showStatus(true, waiting.copy().withStyle(ChatFormatting.YELLOW));
        calls.start(operation, found -> {
            busy = false;
            status = defaultStatus();
            show(new BackupImportPreviewScreen(this, facade, found));
        }, failure -> {
            LOGGER.warn("Import preview failed: {}", FailureMessages.text(failure));
            showStatus(false, Component.translatable(
                    "screen.worldarchive.import.read_failed", FailureMessages.text(failure))
                    .withStyle(ChatFormatting.RED));
        }, found -> imports.discard(found.token()));
    }

    private void showStatus(boolean working, Component message) {
        busy = working;
        status = message;
        rebuildWidgets();
    }

    private static Component defaultStatus() {
        return Component.translatable("screen.worldarchive.import.choose_source").withStyle(ChatFormatting.GRAY);
    }

    @Override
    public void removed() {
        CompletableFuture<FolderSelectionResult> request = picker;
        picker = null;
        if (request != null) {
            request.cancel(false);
        }
        super.removed();
    }
}
