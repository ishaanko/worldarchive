package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.core.CaptureChangedException;
import dev.ishaanko.worldarchive.core.RestoreBackupResult;
import dev.ishaanko.worldarchive.model.BackupOperation;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.BackupStatus;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationProgress;
import dev.ishaanko.worldarchive.model.ProgressListener;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.storage.git.GitConversion;
import dev.ishaanko.worldarchive.support.AsyncTasks;
import dev.ishaanko.worldarchive.ui.model.BackupOutcomeSummary;
import dev.ishaanko.worldarchive.ui.model.BackupRow;
import dev.ishaanko.worldarchive.ui.model.BackupText;
import dev.ishaanko.worldarchive.ui.model.DeleteBatchSummary;
import dev.ishaanko.worldarchive.ui.model.GitConversionSummary;
import dev.ishaanko.worldarchive.ui.model.ScreenGeometry;
import dev.ishaanko.worldarchive.ui.model.SyncBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

final class BackupOperationScreen<T> extends ColumnScreen {
    private static final int BAR_BACKGROUND = 0xFF303030;
    private static final int BAR_PROGRESS = 0xFF5AAE61;
    private static final int BAR_BORDER = 0xFFA0A0A0;
    private static final double STARTING_FRACTION = 0.05;

    private final OperationStarter<T> starter;
    private final Optional<CancelText> cancelText;
    private final Function<T, Presentation> outcome;
    private final Consumer<T> finished;
    private final ScreenCalls calls = new ScreenCalls(this);
    private CompletableFuture<T> attempt;
    private AtomicReference<OperationProgress> pendingProgress;
    private OperationProgress progress;
    private State state = State.RUNNING;
    private Presentation presentation =
            Presentation.waiting(Component.translatable("screen.worldarchive.operation.queued"));

    private enum State {
        RUNNING,
        CANCELLING,
        FINISHED,
        RETRYABLE
    }

    private BackupOperationScreen(
            Screen parent,
            Component title,
            OperationStarter<T> starter,
            Optional<CancelText> cancelText,
            Function<T, Presentation> outcome,
            Consumer<T> finished) {
        super(title, parent, 180, 440, 24);
        this.starter = starter;
        this.cancelText = cancelText;
        this.outcome = outcome;
        this.finished = finished;
    }

    private static <T> BackupOperationScreen<T> of(
            Screen parent,
            BackupOperation operation,
            Component title,
            OperationStarter<T> starter,
            Function<T, Presentation> outcome) {
        return new BackupOperationScreen<>(parent, title, starter, cancelText(operation), outcome, _ -> {
        });
    }

    static BackupOperationScreen<BackupResult> backupResult(
            Screen parent, BackupOperation operation, Component title, OperationStarter<BackupResult> starter) {
        return of(parent, operation, title, starter, result -> {
            BackupOutcomeSummary summary = BackupOutcomeSummary.from(operation, result);
            return Presentation.finished(
                    Component.literal(summary.headline()), color(summary.status()), literal(summary.lines()));
        });
    }

    static BackupOperationScreen<List<BackupResult>> deleteBatch(
            Screen parent, Component title, OperationStarter<List<BackupResult>> starter, List<BackupRow> rows) {
        return of(parent, BackupOperation.DELETE, title, starter, results -> {
            DeleteBatchSummary summary = DeleteBatchSummary.from(results, rows);
            return Presentation.finished(deleteHeadline(summary), color(summary.status()), deleteDetails(summary));
        });
    }

    private static Component deleteHeadline(DeleteBatchSummary summary) {
        boolean one = summary.total() == 1;
        if (summary.deleted() == summary.total()) {
            return one
                    ? Component.translatable("screen.worldarchive.operation.delete_done_one")
                    : Component.translatable("screen.worldarchive.operation.delete_done_many", summary.total());
        }
        if (summary.deleted() > 0) {
            return Component.translatable(
                    "screen.worldarchive.operation.delete_partial", summary.deleted(), summary.total());
        }
        if (summary.partlyDeleted()) {
            return Component.translatable(one
                    ? "screen.worldarchive.operation.delete_copies_one"
                    : "screen.worldarchive.operation.delete_copies_many");
        }
        return Component.translatable("screen.worldarchive.operation.delete_none");
    }

    private static List<Component> deleteDetails(DeleteBatchSummary summary) {
        List<Component> lines = new ArrayList<>();
        if (summary.partlyDeleted()) {
            lines.add(Component.translatable("screen.worldarchive.operation.delete_again"));
        }
        summary.shown().forEach(detail -> lines.add(detail.removed()
                .map(removed -> Component.translatable("screen.worldarchive.operation.delete_copy_left",
                        detail.name(), copyName(removed), copyName(detail.copy()), detail.reason()))
                .orElseGet(() -> Component.translatable("screen.worldarchive.operation.delete_copy",
                        detail.name(), copyName(detail.copy()), detail.reason()))));
        if (summary.more() > 0) {
            lines.add(Component.translatable("screen.worldarchive.operation.sync_batch_more", summary.more()));
        }
        return lines;
    }

    private static Component copyName(DestinationType type) {
        return Component.translatable(switch (type) {
            case GIT -> "screen.worldarchive.row.copies_git";
            case ZIP -> "screen.worldarchive.row.copies_zip";
        });
    }

    static BackupOperationScreen<List<BackupResult>> syncBatch(
            Screen parent, Component title, SyncBatch batch, OperationStarter<List<BackupResult>> starter) {
        int total = batch.rows().size();
        OperationStarter<List<BackupResult>> counting = listener -> starter.start(update -> batch
                .inBatch(update, position -> Component.translatable(
                        "screen.worldarchive.operation.sync_batch_progress", position, total, update.message())
                        .getString())
                .ifPresent(listener::onProgress));
        CancelText cancel = new CancelText(
                "screen.worldarchive.operation.sync_cancelling",
                "screen.worldarchive.operation.sync_cancelled",
                "screen.worldarchive.operation.sync_batch_cancelled_detail");
        return new BackupOperationScreen<>(parent, title, counting, Optional.of(cancel), results -> {
            SyncBatch.Summary summary = batch.summarize(results);
            return Presentation.finished(syncHeadline(summary), color(summary.status()), syncDetails(summary));
        }, _ -> {
        });
    }

    private static Component syncHeadline(SyncBatch.Summary summary) {
        boolean one = summary.total() == 1;
        if (summary.uploaded() == summary.total()) {
            return one
                    ? Component.translatable("screen.worldarchive.operation.sync_batch_done_one")
                    : Component.translatable("screen.worldarchive.operation.sync_batch_done_many", summary.total());
        }
        if (summary.uploaded() == 0) {
            return one
                    ? Component.translatable("screen.worldarchive.operation.sync_batch_none_one")
                    : Component.translatable("screen.worldarchive.operation.sync_batch_none_many", summary.total());
        }
        return Component.translatable(
                "screen.worldarchive.operation.sync_batch_partial", summary.uploaded(), summary.total());
    }

    private static List<Component> syncDetails(SyncBatch.Summary summary) {
        List<Component> lines = new ArrayList<>();
        if (summary.notSent() > 0) {
            lines.add(Component.translatable("screen.worldarchive.operation.sync_batch_not_sent", summary.notSent()));
        }
        Component fallback = Component.translatable("screen.worldarchive.operation.sync_batch_not_uploaded");
        summary.shown().forEach(failure -> lines.add(Component.literal(failure.name() + BackupText.SEPARATOR
                + failure.reason().orElseGet(fallback::getString))));
        if (summary.more() > 0) {
            lines.add(Component.translatable("screen.worldarchive.operation.sync_batch_more", summary.more()));
        }
        return lines;
    }

    static BackupOperationScreen<GitConversion> conversion(
            Screen parent, Component title, OperationStarter<GitConversion> starter) {
        return of(parent, BackupOperation.CONVERT, title, starter, conversion -> {
            GitConversionSummary summary = GitConversionSummary.of(conversion);
            return Presentation.finished(
                    conversionHeadline(summary), color(summary.status()), conversionDetails(summary));
        });
    }

    private static Component conversionHeadline(GitConversionSummary summary) {
        int converted = summary.converted();
        return switch (summary.status()) {
            case SUCCESS -> switch (converted) {
                case 0 -> Component.translatable("screen.worldarchive.operation.convert_nothing");
                case 1 -> Component.translatable("screen.worldarchive.operation.convert_done_one");
                default -> Component.translatable("screen.worldarchive.operation.convert_done_many", converted);
            };
            case PARTIAL_SUCCESS -> Component.translatable("screen.worldarchive.operation.convert_partial",
                    converted, summary.shown().size() + summary.more());
            case FAILED, SKIPPED -> Component.translatable("screen.worldarchive.operation.convert_none");
        };
    }

    private static List<Component> conversionDetails(GitConversionSummary summary) {
        List<Component> lines = new ArrayList<>();
        if (summary.unchanged() > 0) {
            lines.add(Component.translatable("screen.worldarchive.operation.convert_unchanged", summary.unchanged()));
        }
        if (summary.converted() > 0) {
            lines.add(Component.translatable("screen.worldarchive.operation.convert_freed", summary.freed()));
            lines.add(Component.translatable("screen.worldarchive.operation.convert_sync"));
        }
        summary.shown().forEach(failure -> lines.add(
                Component.literal(failure.name() + BackupText.SEPARATOR + failure.reason())));
        if (summary.more() > 0) {
            lines.add(Component.translatable("screen.worldarchive.operation.sync_batch_more", summary.more()));
        }
        return lines;
    }

    static BackupOperationScreen<RestoreBackupResult> restore(
            Screen parent,
            Component title,
            OperationStarter<RestoreBackupResult> starter,
            Consumer<RestoreBackupResult> restored) {
        return new BackupOperationScreen<>(parent, title, starter, cancelText(BackupOperation.RESTORE),
                result -> Presentation.finished(
                        Component.translatable("screen.worldarchive.operation.restored"),
                        ChatFormatting.GREEN,
                        List.of(Component.translatable("screen.worldarchive.operation.restored_detail",
                                result.restoredWorldDirectory().getFileName().toString()))),
                restored);
    }

    @Override
    public void added() {
        super.added();
        if (attempt == null) {
            start();
        }
    }

    @Override
    protected void init() {
        addTitle(ScreenGeometry.anchorMiddle(10, height, -88));
        addLine(presentation.headline(), ScreenGeometry.anchorMiddle(34, height, -62), 20);
        if (!presentation.details().isEmpty()) {
            addRenderableWidget(centeredText(CommonComponents.joinLines(presentation.details()),
                    ScreenGeometry.anchorMiddle(58, height, -36))
                    .setMaxRows(11));
        }
        addButtons();
    }

    private void addButtons() {
        int y = Math.min(height - 28, height / 2 + 72);
        if (state == State.RETRYABLE) {
            addButton(Component.translatable("screen.worldarchive.operation.retry"),
                    width / 2 - 123, y, 120, this::start);
            addButton(CommonComponents.GUI_DONE, width / 2 + 3, y, 120, this::onClose);
        } else if (state == State.FINISHED) {
            addButton(CommonComponents.GUI_DONE, width / 2 - 75, y, 150, this::onClose);
        } else if (cancelText.isPresent()) {
            Component label = Component.translatable(state == State.CANCELLING
                    ? cancelText.get().cancelling()
                    : "screen.worldarchive.operation.cancel");
            addButton(label, width / 2 - 75, y, 150, this::cancel).active = state == State.RUNNING;
        } else {
            addButton(Component.translatable("screen.worldarchive.operation.wait"), width / 2 - 75, y, 150, () -> {
            }).active = false;
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics) {
        super.extractRenderState(graphics);
        if (closable()) {
            return;
        }
        int barWidth = Math.min(360, Math.max(120, width - 48));
        int x = (width - barWidth) / 2;
        int y = height / 2 + 42;
        graphics.fill(x, y, x + barWidth, y + 10, BAR_BACKGROUND);
        graphics.outline(x, y, barWidth, 10, BAR_BORDER);
        double fraction = progress == null ? STARTING_FRACTION : progress.fraction().orElse(STARTING_FRACTION);
        int filled = Math.max(1, (int) Math.round((barWidth - 2) * fraction));
        graphics.fill(x + 1, y + 1, x + 1 + filled, y + 9, BAR_PROGRESS);
    }

    private void start() {
        AtomicReference<OperationProgress> slot = new AtomicReference<>();
        pendingProgress = slot;
        progress = null;
        state = State.RUNNING;
        if (attempt != null) {
            presentation = Presentation.waiting(Component.translatable("screen.worldarchive.operation.retrying"));
            rebuildIfInitialized();
        }
        attempt = calls.start(() -> starter.start(update -> offerProgress(slot, update)), this::succeed, this::fail)
                .toCompletableFuture();
    }

    private void cancel() {
        if (state != State.RUNNING) {
            return;
        }
        state = State.CANCELLING;
        presentation = Presentation.waiting(Component.translatable(cancelText.orElseThrow().cancelling()));
        rebuildIfInitialized();
        attempt.cancel(true);
    }

    // Workers report once per copied file: only the newest event is kept, with at most one render task to read it.
    private void offerProgress(AtomicReference<OperationProgress> slot, OperationProgress update) {
        if (update != null && slot.getAndSet(update) == null) {
            minecraft.schedule(() -> showProgress(slot));
        }
    }

    private void showProgress(AtomicReference<OperationProgress> slot) {
        OperationProgress update = slot.getAndSet(null);
        if (update == null || slot != pendingProgress) {
            return;
        }
        boolean messageChanged = progress == null || !progress.message().equals(update.message());
        progress = update;
        if (state == State.RUNNING && messageChanged) {
            presentation = Presentation.waiting(Component.literal(update.message()));
            rebuildIfInitialized();
        }
    }

    private void succeed(T result) {
        state = State.FINISHED;
        presentation = outcome.apply(result);
        rebuildIfInitialized();
        finished.accept(result);
    }

    private void fail(Throwable failure) {
        boolean worldChanged = SafeText.unwrap(failure) instanceof CaptureChangedException;
        state = worldChanged ? State.RETRYABLE : State.FINISHED;
        if (AsyncTasks.isCancellation(failure)) {
            presentation = cancelText
                    .map(cancel -> Presentation.finished(
                            Component.translatable(cancel.cancelled()),
                            ChatFormatting.YELLOW,
                            List.of(Component.translatable(cancel.detail()))))
                    .orElseGet(() -> Presentation.finished(
                            Component.translatable("screen.worldarchive.operation.stopped"),
                            ChatFormatting.YELLOW,
                            List.of()));
        } else {
            List<Component> lines = new ArrayList<>(literal(List.of(FailureMessages.text(failure))));
            if (worldChanged) {
                lines.add(Component.translatable("screen.worldarchive.operation.world_changed"));
            }
            presentation = Presentation.finished(
                    Component.translatable("screen.worldarchive.operation.failed"), ChatFormatting.RED, lines);
        }
        rebuildIfInitialized();
    }

    @Override
    boolean closable() {
        return state == State.FINISHED || state == State.RETRYABLE;
    }

    private static ChatFormatting color(BackupStatus status) {
        return switch (status) {
            case SUCCESS -> ChatFormatting.GREEN;
            case PARTIAL_SUCCESS, SKIPPED -> ChatFormatting.YELLOW;
            case FAILED -> ChatFormatting.RED;
        };
    }

    private static List<Component> literal(List<String> text) {
        return text.stream().<Component>map(Component::literal).toList();
    }

    /** Delete cannot be cancelled: stopped halfway it would leave a backup with only some of its copies. */
    private static Optional<CancelText> cancelText(BackupOperation operation) {
        return Optional.ofNullable(switch (operation) {
            case CREATE -> new CancelText(
                    "screen.worldarchive.operation.cancelling",
                    "screen.worldarchive.operation.cancelled",
                    "screen.worldarchive.operation.cancelled_detail");
            case SYNC -> new CancelText(
                    "screen.worldarchive.operation.sync_cancelling",
                    "screen.worldarchive.operation.sync_cancelled",
                    "screen.worldarchive.operation.sync_cancelled_detail");
            case VERIFY -> new CancelText(
                    "screen.worldarchive.operation.verify_cancelling",
                    "screen.worldarchive.operation.verify_cancelled",
                    "screen.worldarchive.operation.verify_cancelled_detail");
            case RESTORE -> new CancelText(
                    "screen.worldarchive.operation.restore_cancelling",
                    "screen.worldarchive.operation.restore_cancelled",
                    "screen.worldarchive.operation.restore_cancelled_detail");
            case CONVERT -> new CancelText(
                    "screen.worldarchive.operation.convert_cancelling",
                    "screen.worldarchive.operation.convert_cancelled",
                    "screen.worldarchive.operation.convert_cancelled_detail");
            case DELETE -> null;
        });
    }

    @FunctionalInterface
    interface OperationStarter<T> {
        CompletionStage<T> start(ProgressListener listener);
    }

    private record CancelText(String cancelling, String cancelled, String detail) {
    }

    private record Presentation(Component headline, List<Component> details) {
        private static Presentation waiting(Component message) {
            return new Presentation(message.copy().withStyle(ChatFormatting.GRAY), List.of());
        }

        private static Presentation finished(Component headline, ChatFormatting color, List<Component> details) {
            return new Presentation(headline.copy().withStyle(color), details);
        }
    }
}
