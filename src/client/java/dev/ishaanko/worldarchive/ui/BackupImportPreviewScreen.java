package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.importing.ImportDisposition;
import dev.ishaanko.worldarchive.importing.ImportPreview;
import dev.ishaanko.worldarchive.importing.ImportPreviewItem;
import dev.ishaanko.worldarchive.importing.ImportSummary;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.ui.model.BackupText;
import dev.ishaanko.worldarchive.ui.model.Paging;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lets the player choose which found backups to import. The import runs from the preview that the service pinned, so it
 * imports exactly what this screen showed; leaving without importing discards it.
 */
public final class BackupImportPreviewScreen extends ColumnScreen {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");

    private final BackupClientFacade facade;
    private final ImportPreview preview;
    private final Set<BackupId> selected = new HashSet<>();
    private final ScreenCalls calls = new ScreenCalls(this);
    private Component status;
    private State state = State.CHOOSING;
    private int page;

    private enum State {
        CHOOSING,
        IMPORTING,
        /** The preview is used up. */
        FINISHED
    }

    public BackupImportPreviewScreen(Screen parent, BackupClientFacade facade, ImportPreview preview) {
        super(Component.translatable("screen.worldarchive.import.preview_title"), parent, 240, 450, 24);
        this.facade = facade;
        this.preview = preview;
        preview.items().stream()
                .filter(BackupImportPreviewScreen::actionable)
                .forEach(item -> selected.add(item.manifest().backupId()));
        updateSelectionStatus();
    }

    @Override
    protected void init() {
        addTitle(12);
        addText(summaryText(), 34, 2);
        int fitting = Math.min(7, (height - 126) / ROW_HEIGHT);
        Paging paging = addPage(preview.items(), page, fitting, 58, ROW_HEIGHT, this::addItem);
        page = paging.pageIndex();
        addText(status, height - 72, 2);
        addFooter(paging);
    }

    private void addItem(ImportPreviewItem item, int y) {
        BackupId backupId = item.manifest().backupId();
        Component text = Component.literal(item.manifest().worldName()
                        + BackupText.SEPARATOR + BackupText.dateTime(item.manifest().createdAt())
                        + BackupText.SEPARATOR)
                .append(disposition(item.disposition()));
        Component label = actionable(item) ? Widgets.checkbox(selected.contains(backupId), text) : text;
        addButton(label, left(), y, contentWidth(), () -> {
            if (!selected.remove(backupId)) {
                selected.add(backupId);
            }
            updateSelectionStatus();
            rebuildWidgets();
        }).active = state == State.CHOOSING && actionable(item);
    }

    private void addFooter(Paging paging) {
        List<Button> buttons = new ArrayList<>(Widgets.pageButtons(paging, index -> {
            page = index;
            rebuildWidgets();
        }));
        Button confirm = Widgets.button(
                Component.translatable("screen.worldarchive.import.import_selected"), this::execute);
        confirm.active = state == State.CHOOSING && !selected.isEmpty();
        buttons.add(confirm);
        buttons.add(Widgets.button(CommonComponents.GUI_BACK, this::onClose));
        buttons.forEach(button -> button.active &= state != State.IMPORTING);
        addButtonRow(height - 28, buttons);
    }

    private void execute() {
        state = State.IMPORTING;
        status = Component.translatable("screen.worldarchive.import.importing").withStyle(ChatFormatting.YELLOW);
        rebuildWidgets();
        calls.start(
                () -> facade.importService().execute(preview.token(), Set.copyOf(selected)),
                this::imported,
                this::importFailed);
    }

    private void imported(ImportSummary summary) {
        state = State.FINISHED;
        boolean clean = summary.conflicts() == 0 && summary.issues() == 0 && summary.added() + summary.merged() > 0;
        status = Component.literal(summary.message())
                .withStyle(clean ? ChatFormatting.GREEN : ChatFormatting.YELLOW);
        rebuildWidgets();
    }

    private void importFailed(Throwable failure) {
        state = State.FINISHED;
        LOGGER.warn("Import failed: {}", FailureMessages.text(failure));
        status = Component.translatable("screen.worldarchive.import.stopped", FailureMessages.text(failure))
                .withStyle(ChatFormatting.RED);
        rebuildWidgets();
    }

    private void updateSelectionStatus() {
        status = (preview.issues().isEmpty()
                        ? Component.translatable("screen.worldarchive.import.selected", selected.size())
                        : Component.translatable("screen.worldarchive.import.selected_issues",
                                selected.size(), preview.issues().size()))
                .withStyle(ChatFormatting.GRAY);
    }

    private Component summaryText() {
        long conflicts = preview.items().stream()
                .filter(item -> item.disposition() == ImportDisposition.CONFLICT)
                .count();
        int found = preview.items().size();
        return Component.translatable(
                "screen.worldarchive.import.summary",
                Component.translatable(switch (preview.kind()) {
                    case GIT -> "screen.worldarchive.import.source.git";
                    case ZIP -> "screen.worldarchive.import.source.zip";
                    case LOCAL_REBUILD -> "screen.worldarchive.import.source.stored";
                }),
                found == 1
                        ? Component.translatable("screen.worldarchive.import.found_one")
                        : Component.translatable("screen.worldarchive.import.found_many", found),
                preview.actionableCount(),
                conflicts);
    }

    private static Component disposition(ImportDisposition disposition) {
        return Component.translatable(switch (disposition) {
            case ADD -> "screen.worldarchive.import.disposition.add";
            case MERGE -> "screen.worldarchive.import.disposition.merge";
            case UNCHANGED -> "screen.worldarchive.import.disposition.unchanged";
            case CONFLICT -> "screen.worldarchive.import.disposition.conflict";
        });
    }

    private static boolean actionable(ImportPreviewItem item) {
        return item.disposition() == ImportDisposition.ADD || item.disposition() == ImportDisposition.MERGE;
    }

    @Override
    boolean closable() {
        return state != State.IMPORTING;
    }

    @Override
    public void onClose() {
        if (state == State.CHOOSING) {
            facade.importService().discard(preview.token());
        }
        super.onClose();
    }
}
