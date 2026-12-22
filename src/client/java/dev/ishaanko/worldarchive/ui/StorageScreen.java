package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.storage.management.CleanupPlan;
import dev.ishaanko.worldarchive.storage.management.StorageForecast;
import dev.ishaanko.worldarchive.storage.management.StorageOverview;
import dev.ishaanko.worldarchive.ui.model.BackupText;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.StoragePolicyInput;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * One world's storage use, limit and keep counts, the way into a cleanup that the player reviews, and, while Git backups
 * in the old format remain, the way into converting them.
 */
final class StorageScreen extends ColumnScreen {
    private static final int CONVERSION_ROW_Y = 214;
    // The shortest screen on which the convert row clears the status line above the bottom buttons.
    private static final int CONVERSION_ROW_SCREEN_HEIGHT = CONVERSION_ROW_Y + 20 + 48;

    private final BackupWorldContext world;
    private final BackupClientFacade facade;
    private final ScreenCalls calls = new ScreenCalls(this);
    private StorageOverview overview;
    private Component status = gray("screen.worldarchive.storage.loading");
    private String limit = "";
    private String daily = Integer.toString(StoragePolicy.DEFAULT_DAILY_COPIES);
    private String weekly = Integer.toString(StoragePolicy.DEFAULT_WEEKLY_COPIES);
    private String monthly = Integer.toString(StoragePolicy.DEFAULT_MONTHLY_COPIES);
    private boolean busy = true;
    private int oldGitBackups;
    /** The fields differ from the saved policy, which is the one a cleanup would use. */
    private boolean edited;

    StorageScreen(Screen parent, BackupWorldContext world, BackupClientFacade facade) {
        super(Component.translatable("screen.worldarchive.storage.title", world.displayName()), parent, 230, 430, 24);
        this.world = world;
        this.facade = facade;
    }

    @Override
    public void added() {
        super.added();
        load();
    }

    @Override
    protected void init() {
        addTitle(10);
        if (overview == null) {
            addText(status, 42, 4);
            addButton(CommonComponents.GUI_BACK, left(), height - 28, contentWidth(), this::onClose);
            return;
        }
        addUsage();
        addPolicyFields();
        boolean conversionRow = oldGitBackups > 0 && height >= CONVERSION_ROW_SCREEN_HEIGHT;
        if (conversionRow) {
            addConversion();
        }
        addActions(oldGitBackups > 0 && !conversionRow);
    }

    // A screen too short for this row gets the button in the bottom row, with the line as its tooltip.
    private void addConversion() {
        int buttonWidth = 80;
        Component line = conversionLine();
        StringWidget widget = new StringWidget(left(), CONVERSION_ROW_Y, contentWidth() - buttonWidth - Widgets.GAP,
                20, line.copy().withStyle(ChatFormatting.GRAY), font);
        widget.setTooltip(Tooltip.create(line));
        addRenderableOnly(widget);
        Button convert = convertButton();
        convert.setRectangle(buttonWidth, 20, left() + contentWidth() - buttonWidth, CONVERSION_ROW_Y);
        addRenderableWidget(convert);
    }

    private Component conversionLine() {
        return oldGitBackups == 1
                ? Component.translatable("screen.worldarchive.storage.old_git_one")
                : Component.translatable("screen.worldarchive.storage.old_git_many", oldGitBackups);
    }

    private Button convertButton() {
        Button convert = Widgets.button(
                Component.translatable("screen.worldarchive.storage.convert"), this::confirmConversion);
        convert.active = !busy;
        return convert;
    }

    private void confirmConversion() {
        Component title = Component.translatable("screen.worldarchive.storage.convert_title");
        show(new BackupConfirmationScreen(this, title,
                Component.translatable("screen.worldarchive.storage.convert_prompt", oldGitBackups, world.displayName()),
                Component.translatable("screen.worldarchive.storage.convert"),
                () -> show(BackupOperationScreen.conversion(this, title,
                        listener -> facade.convertGitBackups(world.worldId(), listener)))));
    }

    private void addUsage() {
        StoragePolicy policy = overview.policy();
        String used = BackupText.bytes(overview.totalBytes());
        addLine(policy.budgetEnabled()
                ? Component.translatable("screen.worldarchive.storage.used", used,
                        BackupText.bytes(policy.budgetBytes()))
                : Component.translatable("screen.worldarchive.storage.used_no_limit", used), 38, 18);
        Component breakdown = Component.translatable("screen.worldarchive.storage.breakdown",
                BackupText.bytes(overview.gitBytes()), BackupText.bytes(overview.zipBytes()));
        if (overview.unmeteredStoragePresent()) {
            breakdown = breakdown.copy()
                    .append("  ·  ")
                    .append(Component.translatable("screen.worldarchive.storage.not_counted"));
        }
        addLine(breakdown.copy().withStyle(ChatFormatting.GRAY), 58, 18)
                .setTooltip(Tooltip.create(Component.translatable("screen.worldarchive.storage.breakdown_tooltip")));
        addLine(forecast(overview.forecast()).copy().withStyle(overview.cleanupReviewRecommended()
                ? ChatFormatting.YELLOW
                : ChatFormatting.GRAY), 78, 18);
    }

    private void addPolicyFields() {
        int labelWidth = Math.min(105, contentWidth() / 3);
        addRenderableOnly(Widgets.label(font, left(), 106, labelWidth, 20,
                Component.translatable("screen.worldarchive.storage.limit")));
        field(left() + labelWidth, 106, contentWidth() - labelWidth, limit, value -> limit = value)
                .setHint(Component.translatable("screen.worldarchive.storage.limit_hint"));
        int fieldWidth = (contentWidth() - Widgets.GAP * 2) / 3;
        int step = fieldWidth + Widgets.GAP;
        countField(left(), fieldWidth, "screen.worldarchive.storage.daily", daily, value -> daily = value);
        countField(left() + step, fieldWidth, "screen.worldarchive.storage.weekly", weekly, value -> weekly = value);
        countField(left() + step * 2, fieldWidth, "screen.worldarchive.storage.monthly", monthly,
                value -> monthly = value);
        addText(gray("screen.worldarchive.storage.keep_help"), 184, 2);
    }

    private void countField(int x, int fieldWidth, String labelKey, String value, Consumer<String> update) {
        addRenderableOnly(Widgets.label(font, x, 142, fieldWidth, 16, Component.translatable(labelKey)));
        field(x, 159, fieldWidth, value, update);
    }

    private EditBox field(int x, int y, int fieldWidth, String value, Consumer<String> update) {
        EditBox field = new EditBox(font, x, y, fieldWidth, 20, Component.empty());
        field.setMaxLength(16);
        field.setValue(value);
        field.setResponder(next -> {
            update.accept(next);
            edited = true;
        });
        field.active = !busy;
        return addRenderableWidget(field);
    }

    private void addActions(boolean withConvert) {
        int y = height - 28;
        Button save = Widgets.button(Component.translatable("screen.worldarchive.storage.save"), this::save);
        save.active = !busy;
        Button review = Widgets.button(Component.translatable("screen.worldarchive.storage.review"), this::review);
        review.active = !busy && !edited && overview.policy().budgetEnabled();
        if (edited) {
            review.setTooltip(Tooltip.create(Component.translatable("screen.worldarchive.storage.save_first")));
        } else if (!overview.policy().budgetEnabled()) {
            review.setTooltip(Tooltip.create(Component.translatable("screen.worldarchive.storage.no_limit")));
        }
        Button back = Widgets.button(CommonComponents.GUI_BACK, this::onClose);
        back.active = !busy;
        List<Button> buttons = new ArrayList<>(List.of(save, review));
        if (withConvert) {
            Button convert = convertButton();
            convert.setTooltip(Tooltip.create(conversionLine()));
            buttons.add(convert);
        }
        buttons.add(back);
        addButtonRow(y, buttons);
        addLine(status, y - 20, 16).setTooltip(Tooltip.create(status));
    }

    // Only Esc waits: the Back button shown while loading stays usable.
    @Override
    public boolean shouldCloseOnEsc() {
        return !busy;
    }

    private void load() {
        busy = true;
        calls.start(() -> facade.storageOverview(world.worldId()), this::showOverview, this::showFailure);
        calls.start(() -> facade.oldFormatGitBackups(world.worldId()), this::showOldGitBackups,
                _ -> showOldGitBackups(0));
    }

    private void showOldGitBackups(int count) {
        oldGitBackups = count;
        rebuildWidgets();
    }

    private void showOverview(StorageOverview loaded) {
        busy = false;
        overview = loaded;
        if (!edited) {
            StoragePolicy policy = loaded.policy();
            limit = StoragePolicyInput.limitText(policy);
            daily = Integer.toString(policy.dailyCopies());
            weekly = Integer.toString(policy.weeklyCopies());
            monthly = Integer.toString(policy.monthlyCopies());
        }
        status = loaded.cleanupReviewRecommended()
                ? Component.translatable("screen.worldarchive.storage.near_limit").withStyle(ChatFormatting.YELLOW)
                : gray("screen.worldarchive.storage.up_to_date");
        rebuildWidgets();
    }

    private void save() {
        Optional<StoragePolicy> policy = StoragePolicyInput.parse(limit, daily, weekly, monthly);
        if (policy.isEmpty()) {
            status = Component.translatable("screen.worldarchive.storage.invalid").withStyle(ChatFormatting.RED);
            rebuildWidgets();
            return;
        }
        work(gray("screen.worldarchive.storage.saving"));
        calls.start(() -> facade.saveStoragePolicy(world.worldId(), policy.get()), _ -> {
            edited = false;
            load();
        }, this::showFailure);
    }

    // A prepared plan that is left unused expires by itself.
    private void review() {
        work(gray("screen.worldarchive.storage.preparing"));
        calls.start(() -> facade.prepareCleanup(world.worldId()), this::showPlan, this::showFailure);
    }

    private void work(Component message) {
        busy = true;
        status = message;
        rebuildWidgets();
    }

    private void showPlan(CleanupPlan plan) {
        busy = false;
        show(new CleanupPreviewScreen(this, world, facade, plan));
    }

    private void showFailure(Throwable failure) {
        busy = false;
        status = FailureMessages.status(failure);
        rebuildWidgets();
    }

    private static Component gray(String key) {
        return Component.translatable(key).withStyle(ChatFormatting.GRAY);
    }

    private static Component forecast(StorageForecast forecast) {
        return switch (forecast.state()) {
            case DISABLED -> Component.translatable("screen.worldarchive.storage.forecast.disabled");
            case LEARNING -> Component.translatable("screen.worldarchive.storage.forecast.learning");
            case STABLE -> Component.translatable("screen.worldarchive.storage.forecast.stable");
            case REACHED -> Component.translatable("screen.worldarchive.storage.forecast.reached");
            case ESTIMATED -> {
                var days = forecast.daysRemaining().orElseThrow();
                yield days == 1
                        ? Component.translatable("screen.worldarchive.storage.forecast.one_day")
                        : Component.translatable("screen.worldarchive.storage.forecast.days", days);
            }
        };
    }
}
