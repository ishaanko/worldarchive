package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.core.BackupService;
import dev.ishaanko.worldarchive.core.DeleteBackupRequest;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.ui.model.BackupAction;
import dev.ishaanko.worldarchive.ui.model.BackupBrowserCapabilities;
import dev.ishaanko.worldarchive.ui.model.BackupRow;
import dev.ishaanko.worldarchive.ui.model.BackupSelection;
import dev.ishaanko.worldarchive.ui.model.BackupSort;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.DeletePrompt;
import dev.ishaanko.worldarchive.ui.model.Paging;
import dev.ishaanko.worldarchive.ui.model.SyncBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * The backups of one world, with a filter, a sort order and pages. Actions and the selected count cover only the
 * selected backups that match the filter: a backup the filter hides is never acted on.
 */
public final class BackupBrowserScreen extends ColumnScreen {
    private static final int BACKUP_ROW_HEIGHT = 38;
    private static final int BACKUP_ROW_STEP = BACKUP_ROW_HEIGHT + 2;
    private static final int FILTER_Y = 41;
    private static final int ROWS_TOP = 64;
    private static final int MAXIMUM_PAGE_SIZE = 100;
    private static final int CAPABILITY_POLL_INTERVAL_TICKS = 20;

    private final BackupWorldContext world;
    private final BackupClientFacade facade;
    private final BackupService service;
    private final ScreenCalls loads = new ScreenCalls(this);
    private final ScreenCalls folders = new ScreenCalls(this);
    private final ScreenCalls polls = new ScreenCalls(this);
    private final BackupSelection selection = new BackupSelection();
    private List<BackupRow> rows = List.of();
    /** The rows that match the filter, in sort order. */
    private List<BackupRow> matching = List.of();
    /** The backups on the current page, for Shift click ranges. */
    private List<BackupId> page = List.of();
    private BackupBrowserCapabilities capabilities =
            new BackupBrowserCapabilities(false, true, Optional.empty(), false, false, Optional.empty());
    private BackupSort sort = BackupSort.NEWEST;
    private String filter = "";
    private int pageIndex;
    private Component status = loadingStatus();
    private boolean loading = true;
    private int pollTicks;
    private boolean pollPending;
    private EditBox filterBox;

    public BackupBrowserScreen(Screen parent, BackupWorldContext world, BackupClientFacade facade) {
        super(Component.translatable("screen.worldarchive.browser.title"), parent, 180, 620, 20);
        this.world = world;
        this.facade = facade;
        service = facade.backupService();
    }

    @Override
    public void added() {
        super.added();
        pollTicks = CAPABILITY_POLL_INTERVAL_TICKS;
        pollPending = false;
        reload();
    }

    /** Polls once a second; a backup of this world that finished meanwhile, as at world exit, reloads the list. */
    @Override
    public void tick() {
        super.tick();
        if (pollPending || --pollTicks > 0) {
            return;
        }
        pollTicks = CAPABILITY_POLL_INTERVAL_TICKS;
        pollPending = true;
        polls.start(() -> facade.browserCapabilities(world), this::polled, _ -> pollPending = false);
    }

    private void polled(BackupBrowserCapabilities updated) {
        pollPending = false;
        if (updated.equals(capabilities)) {
            return;
        }
        boolean backupFinished = capabilities.operationInProgress() && !updated.operationInProgress();
        capabilities = updated;
        if (backupFinished) {
            reload();
        } else {
            refresh();
        }
    }

    @Override
    protected void init() {
        addRenderableOnly(Widgets.title(font, left(), 5, contentWidth(), 18, title));
        addLine(Component.literal(world.displayName()).withStyle(ChatFormatting.GRAY), 22, 16);
        Layout layout = Layout.of(height, capabilities.warning().isPresent());
        addFilterBar();
        int fitting = Math.clamp((layout.paginationY() - ROWS_TOP) / BACKUP_ROW_STEP, 1, MAXIMUM_PAGE_SIZE);
        List<BackupId> shown = new ArrayList<>();
        Paging paging = addPage(matching, pageIndex, fitting, ROWS_TOP, BACKUP_ROW_STEP, (row, y) -> {
            shown.add(row.backupId());
            addRenderableWidget(new BackupRowButton(left(), y, contentWidth(), BACKUP_ROW_HEIGHT, row,
                    selection.contains(row.backupId()), font, this::rowClicked));
        });
        pageIndex = paging.pageIndex();
        page = shown;
        if (!loading && shown.isEmpty()) {
            Component empty = Component.translatable(filter.isBlank()
                    ? "screen.worldarchive.browser.empty"
                    : "screen.worldarchive.browser.no_match");
            addLine(empty.copy().withStyle(ChatFormatting.GRAY), ROWS_TOP + 10, 20);
        }
        addPagination(paging, layout.paginationY());
        capabilities.warning().ifPresent(warning -> addClippable(
                Component.literal(warning).withStyle(ChatFormatting.YELLOW), layout.warningY()));
        addClippable(status, layout.statusY());
        addActions(layout);
    }

    private void addFilterBar() {
        int sortWidth = Math.min(120, Math.max(72, contentWidth() / 4));
        int selectWidth = Math.min(90, Math.max(60, contentWidth() / 5));
        int filterWidth = contentWidth() - sortWidth - selectWidth - 8;
        Component hint = Component.translatable("screen.worldarchive.browser.filter_hint");
        filterBox = new EditBox(font, left(), FILTER_Y, filterWidth, 20, hint);
        filterBox.setMaxLength(128);
        filterBox.setValue(filter);
        filterBox.setHint(hint);
        filterBox.setResponder(this::filterChanged);
        addRenderableWidget(filterBox);
        addButton(Component.translatable("screen.worldarchive.browser.sort", Component.translatable(sort.key())),
                left() + filterWidth + 4, FILTER_Y, sortWidth, this::nextSort);

        List<BackupId> matchingIds = matching.stream().map(BackupRow::backupId).toList();
        Component selectLabel = Component.translatable(selection.coversAll(matchingIds)
                ? "screen.worldarchive.browser.clear"
                : "screen.worldarchive.browser.select_all");
        Button select = addButton(selectLabel, left() + filterWidth + sortWidth + 8, FILTER_Y, selectWidth, () -> {
            selection.selectAllOrClear(matchingIds);
            refresh();
        });
        select.active = !matchingIds.isEmpty();
        select.setTooltip(Tooltip.create(Component.translatable("screen.worldarchive.browser.select_all_tooltip")));
    }

    private void filterChanged(String value) {
        if (!value.equals(filter)) {
            filter = value;
            showFirstPage();
        }
    }

    private void nextSort() {
        sort = BackupSort.values()[(sort.ordinal() + 1) % BackupSort.values().length];
        showFirstPage();
    }

    private void showFirstPage() {
        pageIndex = 0;
        matching = sort.apply(rows, filter);
        refresh();
    }

    private void rowClicked(BackupRow row, InputWithModifiers input) {
        BackupSelection.Click click = input.hasShiftDown()
                ? BackupSelection.Click.EXTEND
                : input.hasControlDownWithQuirk() ? BackupSelection.Click.TOGGLE : BackupSelection.Click.SELECT;
        selection.click(row.backupId(), click, page);
        refresh();
    }

    private void addPagination(Paging paging, int y) {
        int buttonWidth = Math.min(72, Math.max(48, contentWidth() / 5));
        List<Button> pager = Widgets.pageButtons(paging, index -> {
            pageIndex = index;
            refresh();
        });
        pager.getFirst().setRectangle(buttonWidth, 18, left(), y);
        pager.getLast().setRectangle(buttonWidth, 18, left() + contentWidth() - buttonWidth, y);
        pager.forEach(this::addRenderableWidget);
        int selected = selection.rows(matching).size();
        Component summary = selected == 0
                ? Component.translatable("screen.worldarchive.browser.page",
                        paging.pageIndex() + 1, paging.pageCount(), matching.size())
                : Component.translatable("screen.worldarchive.browser.page_selected",
                        paging.pageIndex() + 1, paging.pageCount(), matching.size(), selected);
        addRenderableOnly(new StringWidget(
                left() + buttonWidth + 4, y, contentWidth() - buttonWidth * 2 - 8, 18, summary, font));
    }

    private void addClippable(Component text, int y) {
        addLine(text, y, 14).setTooltip(Tooltip.create(text));
    }

    private void addActions(Layout layout) {
        List<BackupRow> selected = selection.rows(matching);
        BackupBrowserCapabilities now = loading ? capabilities.withOperationInProgress() : capabilities;
        addButtonRow(layout.primaryActionsY(), Stream.of(
                        BackupAction.CREATE, BackupAction.RESTORE, BackupAction.DELETE,
                        BackupAction.SYNC, BackupAction.VERIFY)
                .map(action -> actionButton(action, now, selected))
                .toList());
        List<Button> secondary = Stream.of(BackupAction.OPEN_FOLDER, BackupAction.STORAGE, BackupAction.SETTINGS)
                .map(action -> actionButton(action, now, selected))
                .collect(Collectors.toList());
        secondary.add(Widgets.button(CommonComponents.GUI_DONE, this::onClose));
        addButtonRow(layout.secondaryActionsY(), secondary);
    }

    private Button actionButton(BackupAction action, BackupBrowserCapabilities now, List<BackupRow> selected) {
        boolean counted = selected.size() > 1 && (action == BackupAction.DELETE || action == BackupAction.SYNC);
        Component label = counted
                ? Component.translatable(action.key() + "_count", selected.size())
                : Component.translatable(action.key());
        Button button = Widgets.button(label, () -> run(action));
        Optional<String> reason = action.disabledReason(now, selected);
        button.active = reason.isEmpty();
        reason.ifPresent(key -> button.setTooltip(Tooltip.create(Component.translatable(key))));
        return button;
    }

    // The selection keeps the browser's order, so a delete prompt lists the backups as the browser does.
    private void run(BackupAction action) {
        List<BackupRow> selected = selection.rows(matching);
        Runnable run = switch (action) {
            case CREATE -> () -> show(new BackupCreateScreen(this, label -> openOperation(
                    BackupOperation.CREATE,
                    "screen.worldarchive.browser.creating",
                    listener -> facade.createManualBackup(world, label, listener))));
            case RESTORE -> () -> show(new BackupRestoreScreen(this, parent, world, selected.getFirst(), facade));
            case DELETE -> () -> confirmDelete(selected);
            case SYNC -> () -> sync(selected);
            case VERIFY -> () -> openOperation(
                    BackupOperation.VERIFY,
                    "screen.worldarchive.browser.verifying",
                    listener -> service.verifyBackup(selected.getFirst().backupId(), listener));
            case OPEN_FOLDER -> () -> openFolder(selected);
            case STORAGE -> () -> show(new StorageScreen(this, world, facade));
            case SETTINGS -> this::openSettings;
        };
        run.run();
    }

    private void openOperation(
            BackupOperation operation,
            String titleKey,
            BackupOperationScreen.OperationStarter<BackupResult> starter) {
        show(BackupOperationScreen.backupResult(this, operation, Component.translatable(titleKey), starter));
    }

    private void sync(List<BackupRow> selected) {
        if (selected.size() == 1) {
            openOperation(
                    BackupOperation.SYNC,
                    "screen.worldarchive.browser.syncing",
                    listener -> service.syncBackup(selected.getFirst().backupId(), listener));
            return;
        }
        SyncBatch batch = SyncBatch.of(selected);
        show(BackupOperationScreen.syncBatch(
                this,
                Component.translatable("screen.worldarchive.browser.syncing_many", selected.size()),
                batch,
                listener -> service.syncBackups(world.worldId(), batch.backupIds(), listener)));
    }

    // Each request names the copies its row shows, so a backup that changed since the list loaded is left alone.
    private void confirmDelete(List<BackupRow> selected) {
        List<DeleteBackupRequest> requests = selected.stream()
                .map(row -> new DeleteBackupRequest(world.worldId(), row.backupId(), row.copies()))
                .toList();
        DeletePrompt prompt = new DeletePrompt(selected);
        boolean one = prompt.count() == 1;
        Component deleting = Component.translatable(one
                ? "screen.worldarchive.browser.deleting_one"
                : "screen.worldarchive.browser.deleting_many");
        show(new BackupConfirmationScreen(
                this,
                one
                        ? Component.translatable("screen.worldarchive.delete.title_one")
                        : Component.translatable("screen.worldarchive.delete.title_many", prompt.count()),
                deletePromptText(prompt),
                Component.translatable("screen.worldarchive.browser.action.delete").withStyle(ChatFormatting.RED),
                () -> show(BackupOperationScreen.deleteBatch(
                        this, deleting, listener -> service.deleteBackups(requests, listener), selected))));
    }

    private static Component deletePromptText(DeletePrompt prompt) {
        boolean one = prompt.count() == 1;
        List<Component> lines = new ArrayList<>();
        lines.add(one
                ? Component.translatable("screen.worldarchive.delete.prompt_one")
                : Component.translatable("screen.worldarchive.delete.prompt_many", prompt.count()));
        prompt.shown().forEach(row -> lines.add(Component.literal(BackupRowText.promptLine(row))));
        if (prompt.more() > 0) {
            lines.add(Component.translatable("screen.worldarchive.delete.more", prompt.more()));
        }
        if (prompt.onRemote() > 0) {
            lines.add(one
                    ? Component.translatable("screen.worldarchive.delete.remote_one")
                    : Component.translatable("screen.worldarchive.delete.remote_many", prompt.onRemote()));
        }
        if (prompt.labeled() > 0 && !one) {
            lines.add(Component.translatable("screen.worldarchive.delete.labeled", prompt.labeled()));
        }
        return CommonComponents.joinLines(lines);
    }

    private void openFolder(List<BackupRow> selected) {
        status = Component.translatable("screen.worldarchive.browser.opening_folder").withStyle(ChatFormatting.GRAY);
        refresh();
        Optional<BackupId> only = selected.size() == 1
                ? Optional.of(selected.getFirst().backupId())
                : Optional.empty();
        folders.dropPending();
        folders.start(() -> facade.openManagedFolder(world, only), _ -> {
        }, this::showStatus);
    }

    private void openSettings() {
        try {
            facade.openSettings(this);
        } catch (RuntimeException exception) {
            showStatus(exception);
        }
    }

    private void showStatus(Throwable failure) {
        status = FailureMessages.status(failure);
        refresh();
    }

    private void reload() {
        loading = true;
        status = loadingStatus();
        refresh();
        loads.dropPending();
        loads.start(this::load, this::loaded, failure -> {
            loading = false;
            showStatus(failure);
        });
    }

    // Rows are built on the thread that loaded the records, off the render thread.
    private CompletionStage<BrowserLoad> load() {
        return service.listBackups(Optional.of(world.worldId()))
                .thenApply(records -> records.stream().map(BackupRow::from).toList())
                .thenCombine(facade.browserCapabilities(world), BrowserLoad::new);
    }

    private void loaded(BrowserLoad load) {
        loading = false;
        rows = load.rows();
        capabilities = load.capabilities();
        selection.retain(rows.stream().map(BackupRow::backupId).collect(Collectors.toSet()));
        matching = sort.apply(rows, filter);
        status = Component.empty();
        refresh();
    }

    /** Lays the screen out again; a focused filter box keeps its focus and cursor. */
    private void refresh() {
        if (width == 0 || height == 0) {
            return;
        }
        boolean typing = filterBox != null && filterBox.isFocused();
        int cursor = typing ? filterBox.getCursorPosition() : 0;
        rebuildWidgets();
        if (typing) {
            setInitialFocus(filterBox);
            filterBox.setCursorPosition(cursor);
            filterBox.setHighlightPos(cursor);
        }
    }

    private static Component loadingStatus() {
        return Component.translatable("screen.worldarchive.browser.loading").withStyle(ChatFormatting.GRAY);
    }

    /** The rows below the list keep their distance from the bottom edge, down to a minimum on a short screen. */
    private record Layout(int paginationY, int warningY, int statusY, int primaryActionsY, int secondaryActionsY) {
        private static Layout of(int height, boolean warning) {
            return new Layout(
                    Math.max(88, height - (warning ? 100 : 84)),
                    Math.max(94, height - 80),
                    Math.max(108, height - 64),
                    Math.max(128, height - 48),
                    Math.max(150, height - 24));
        }
    }

    private record BrowserLoad(List<BackupRow> rows, BackupBrowserCapabilities capabilities) {
    }
}
