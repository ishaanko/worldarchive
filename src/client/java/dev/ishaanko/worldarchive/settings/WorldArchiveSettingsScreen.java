package dev.ishaanko.worldarchive.settings;

import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.config.UnreadableConfigurationException;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.ui.Widgets;
import dev.ishaanko.worldarchive.ui.model.FolderSelectionResult;
import dev.ishaanko.worldarchive.ui.model.ScreenGeometry;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

// An async result is applied only while it is still the newest of its kind.
public final class WorldArchiveSettingsScreen extends Screen {
    private static final int FIELD_TEXT_COLOR = 0xFFE0E0E0;
    private static final int ERROR_TEXT_COLOR = 0xFFFF7777;
    private static final int CONTENT_MIN = 180;
    private static final int CONTENT_MAX = 640;
    private static final int CONTENT_MARGIN = 20;
    private static final int MESSAGE_LIMIT = 256;

    SettingsDraft draft;
    SettingsValidation validation;
    Component transientStatus = Component.empty();
    private final Screen parent;
    private final SettingsService settings;
    private final SettingsHealthProbe healthProbe;
    private final WorldSettingsPage worldsPage = new WorldSettingsPage(this);
    private final Map<SettingsField, EditBox> validatedFields = new EnumMap<>(SettingsField.class);
    private final List<Button> browseButtons = new ArrayList<>();
    private SettingsHealthSnapshot healthSnapshot;
    // A short or narrow screen splits the Git and ZIP tabs into sections.
    private boolean paged;
    private int statusY;
    private int buttonsY;
    private SettingsPage page = SettingsPage.GIT;
    private int gitSection;
    private int zipSection;
    private boolean loading = true;
    private boolean closing;
    private UnreadableConfigurationException unreadable;
    private CompletionStage<?> pendingLoad;
    private CompletionStage<?> pendingWrite;
    private CompletableFuture<SettingsValidation> pendingValidation;
    private CompletableFuture<SettingsHealthSnapshot> pendingHealth;
    private CompletableFuture<FolderSelectionResult> pendingFolder;
    private Button saveButton;
    private MultiLineTextWidget statusWidget;

    public WorldArchiveSettingsScreen(Screen parent, SettingsService settings, SettingsHealthProbe healthProbe) {
        super(Component.translatable("screen.worldarchive.settings.title"));
        this.parent = parent;
        this.settings = settings;
        this.healthProbe = healthProbe;
        startDraft();
    }

    @Override
    public void added() {
        super.added();
        if (loading) {
            // A file that could not be read is read again, in case the player fixed it meanwhile.
            awaitLoad(settings.unreadable().isPresent() ? settings.load() : ClientSettingsAccess.ready());
        } else if (unreadable == null) {
            refreshValidation();
            requestHealthProbe();
        }
    }

    @Override
    public void removed() {
        cancelAsyncRequests();
        super.removed();
    }

    @Override
    protected void init() {
        int contentWidth = ScreenGeometry.contentWidth(width, CONTENT_MIN, CONTENT_MAX, CONTENT_MARGIN);
        int screenHeight = Math.max(height, 120);
        paged = screenHeight < 240 || contentWidth < 300;
        statusY = screenHeight - 50;
        buttonsY = screenHeight - 28;
        if (!paged) {
            gitSection = 0;
            zipSection = 0;
        }
        validatedFields.clear();
        browseButtons.clear();
        saveButton = null;
        statusWidget = null;

        int contentX = ScreenGeometry.centerX(width, contentWidth);
        addRenderableWidget(Widgets.title(font, contentX, 5, contentWidth, 18, title));
        if (unreadable != null) {
            addUnreadableView(contentX, contentWidth);
            return;
        }
        addTabs(contentX, contentWidth);
        switch (page) {
            case GIT -> addGitPage(contentX, contentWidth);
            case ZIP -> addZipPage(contentX, contentWidth);
            default -> worldsPage.add(contentX, contentWidth, Math.clamp((screenHeight - 116) / 22, 1, 5));
        }
        addFooter(contentX, contentWidth);
        applyValidationState();
    }

    private void awaitLoad(CompletionStage<WorldArchiveConfig> load) {
        loading = true;
        pendingLoad = load;
        load.whenComplete((_, _) -> minecraft.execute(() -> {
            if (pendingLoad != load || closing) {
                return;
            }
            pendingLoad = null;
            loading = false;
            unreadable = settings.unreadable().orElse(null);
            startDraft();
            if (unreadable == null) {
                refreshValidation();
                requestHealthProbe();
            }
            rebuildIfShown();
        }));
    }

    // unreadable is read from the service only after a load, save or reset finished, so the reset
    // button never shows while a load that may succeed is still running.
    private void startDraft() {
        draft = SettingsDraft.from(settings.current());
        validation = SettingsValidation.valid(draft.base());
        healthSnapshot = SettingsHealthSnapshot.unchecked(draft.probeRequest());
    }

    // Settings that cannot be read are never shown as if they were the player's.
    private void addUnreadableView(int x, int contentWidth) {
        addRenderableWidget(new MultiLineTextWidget(x, 32, SettingsStatusPresenter.unreadable(unreadable), font)
                .setMaxWidth(contentWidth)
                .setMaxRows(8));
        addRenderableWidget(new MultiLineTextWidget(x, statusY, transientStatus, font)
                .setMaxWidth(contentWidth)
                .setMaxRows(2));
        int buttonWidth = Math.min(120, (contentWidth - 4) / 2);
        int buttonX = x + (contentWidth - buttonWidth * 2 - 4) / 2;
        addButton(Component.translatable("screen.worldarchive.settings.reset"),
                buttonX, buttonsY, buttonWidth, pendingWrite == null, this::resetSettings);
        addButton(Component.translatable("gui.cancel"),
                buttonX + buttonWidth + 4, buttonsY, buttonWidth, pendingWrite == null, this::onClose);
    }

    private void resetSettings() {
        if (pendingWrite != null) {
            return;
        }
        CompletionStage<Optional<Path>> request = settings.reset();
        pendingWrite = request;
        transientStatus = Component.translatable("screen.worldarchive.settings.saving");
        rebuildIfShown();
        request.whenComplete((keptCopy, failure) -> minecraft.execute(() -> {
            if (pendingWrite != request || closing) {
                return;
            }
            pendingWrite = null;
            if (failure != null) {
                transientStatus = Component.translatable(
                        "screen.worldarchive.settings.reset_failed",
                        SafeText.from(failure, "the settings file could not be replaced", MESSAGE_LIMIT));
                rebuildIfShown();
                return;
            }
            unreadable = settings.unreadable().orElse(null);
            startDraft();
            transientStatus = keptCopy.<Component>map(copy -> Component.translatable(
                            "screen.worldarchive.settings.reset_done", String.valueOf(copy.getFileName())))
                    .orElseGet(() -> Component.translatable("screen.worldarchive.settings.reset_not_needed"));
            refreshValidation();
            requestHealthProbe();
            rebuildIfShown();
        }));
    }

    Button addButton(Component label, int x, int y, int width, boolean active, Runnable press) {
        Button button = Button.builder(label, _ -> press.run()).bounds(x, y, width, 20).build();
        button.active = active;
        return addRenderableWidget(button);
    }

    private void addTabs(int x, int totalWidth) {
        int gap = 2;
        int tabWidth = (totalWidth - gap * (SettingsPage.values().length - 1)) / SettingsPage.values().length;
        for (SettingsPage candidate : SettingsPage.values()) {
            addButton(Component.translatable(candidate.translationKey()),
                    x + candidate.ordinal() * (tabWidth + gap), 26, tabWidth,
                    candidate != page && !controlsLocked(),
                    () -> {
                        page = candidate;
                        transientStatus = Component.empty();
                        rebuildWidgets();
                    });
        }
    }

    private void addSectionButton(int x, String key, Runnable showSection) {
        addButton(Component.translatable("screen.worldarchive.settings." + key), x, 54, 64, !controlsLocked(), () -> {
            showSection.run();
            rebuildWidgets();
        });
    }

    private void addGitPage(int x, int contentWidth) {
        boolean full = !paged;
        int section = gitSection;
        addGitHeader(x, contentWidth, full, section);
        if (full || section == 0) {
            addFolderRow("screen.worldarchive.settings.repository", SettingsField.GIT_REPOSITORY,
                    x, full ? 76 : 77, contentWidth, 64, true, () -> draft.gitRepository, value -> {
                        draft.gitRepository = value;
                        requestHealthProbe();
                    }).setHint(Component.translatable("screen.worldarchive.settings.path_hint"));
        }
        if (full || section == 1) {
            addRemoteRows(x, full ? 98 : 77, contentWidth);
        }
        if (full || section == 2) {
            addTriggerRow(x, full ? 165 : 77, contentWidth, DestinationType.GIT);
        }
    }

    private void addGitHeader(int x, int contentWidth, boolean full, int section) {
        if (full || section == 0) {
            addCheckbox("screen.worldarchive.settings.git_enabled", draft.gitEnabled, x, 54,
                    full ? contentWidth : contentWidth - 68, enabled -> {
                        draft.gitEnabled = enabled;
                        requestHealthProbe();
                    });
        }
        if (!full) {
            if (section == 0) {
                addSectionButton(x + contentWidth - 64, "more", () -> gitSection = 1);
            } else {
                addSectionButton(x, "back", () -> gitSection = section - 1);
            }
            if (section == 1) {
                addSectionButton(x + contentWidth - 64, "timing", () -> gitSection = 2);
            }
        }
    }

    private void addRemoteRows(int x, int y, int contentWidth) {
        addTextRow("screen.worldarchive.settings.remote_name", draft.gitRemoteName, SettingsField.GIT_REMOTE_NAME,
                x, y, contentWidth, 64, value -> draft.gitRemoteName = value)
                .setHint(Component.translatable("screen.worldarchive.settings.remote_name_hint"));
        addRemoteUploadRow(x, y + 22, contentWidth);
        addTextRow("screen.worldarchive.settings.lfs_patterns", draft.gitLfsPatterns,
                SettingsField.GIT_LFS_PATTERNS, x, y + 44, contentWidth, 2048,
                value -> draft.gitLfsPatterns = value)
                .setHint(Component.translatable("screen.worldarchive.settings.lfs_hint"));
    }

    private void addRemoteUploadRow(int x, int y, int contentWidth) {
        CycleButton<RemoteUpload> upload = CycleButton.builder(
                        (RemoteUpload value) -> Component.translatable(
                                "screen.worldarchive.settings.remote_upload." + value.name().toLowerCase(Locale.ROOT)),
                        draft.gitRemoteUpload)
                .withValues(RemoteUpload.values())
                .create(x, y, contentWidth, 20, Component.translatable("screen.worldarchive.settings.remote_upload"),
                        (_, value) -> {
                            draft.gitRemoteUpload = value;
                            refreshValidation();
                        });
        upload.setTooltip(Tooltip.create(Component.translatable("screen.worldarchive.settings.remote_upload_tooltip")));
        upload.active = !controlsLocked();
        addRenderableWidget(upload);
    }

    private void addZipPage(int x, int contentWidth) {
        boolean full = !paged;
        int section = zipSection;
        if (full || section == 0) {
            addCheckbox("screen.worldarchive.settings.zip_enabled", draft.zipEnabled, x, full ? 53 : 54,
                    full ? contentWidth : contentWidth - 68, enabled -> {
                        draft.zipEnabled = enabled;
                        requestHealthProbe();
                    });
        }
        if (!full) {
            if (section == 0) {
                addSectionButton(x + contentWidth - 64, "timing", () -> zipSection = 1);
            } else {
                addSectionButton(x, "back", () -> zipSection = 0);
            }
        }
        if (full || section == 0) {
            addFolderRow("screen.worldarchive.settings.archive_folder", SettingsField.ZIP_DESTINATION,
                    x, full ? 76 : 77, contentWidth, 64, true, () -> draft.zipDestination, value -> {
                        draft.zipDestination = value;
                        requestHealthProbe();
                    }).setHint(Component.translatable("screen.worldarchive.settings.path_hint"));
        }
        if (full || section == 1) {
            addTriggerRow(x, full ? 102 : 77, contentWidth, DestinationType.ZIP);
        }
    }

    Font settingsFont() {
        return font;
    }

    void addText(AbstractWidget text) {
        addRenderableWidget(text);
    }

    void rebuild() {
        rebuildWidgets();
    }

    private void addFooter(int x, int contentWidth) {
        statusWidget = new MultiLineTextWidget(x, statusY, currentStatus().visible(), font)
                .setMaxWidth(contentWidth)
                .setMaxRows(2);
        updateStatusWidget();
        addRenderableWidget(statusWidget);

        int buttonWidth = Math.min(96, (contentWidth - 8) / 3);
        int buttonX = x + (contentWidth - buttonWidth * 3 - 8) / 2;
        addButton(Component.translatable("screen.worldarchive.settings.defaults"),
                buttonX, buttonsY, buttonWidth, !controlsLocked(), this::restoreDefaults);
        addButton(Component.translatable("gui.cancel"),
                buttonX + buttonWidth + 4, buttonsY, buttonWidth, pendingWrite == null, this::onClose);
        saveButton = addButton(Component.translatable("screen.worldarchive.settings.save"),
                buttonX + (buttonWidth + 4) * 2, buttonsY, buttonWidth, canSave(), this::save);
    }

    Checkbox addCheckbox(String key, boolean selected, int x, int y, int width, Consumer<Boolean> responder) {
        Checkbox checkbox = Checkbox.builder(Component.translatable(key), font)
                .pos(x, y)
                .maxWidth(width)
                .selected(selected)
                .onValueChange((_, value) -> {
                    responder.accept(value);
                    refreshValidation();
                })
                .build();
        checkbox.active = !controlsLocked();
        return addRenderableWidget(checkbox);
    }

    private void addTriggerRow(int x, int y, int width, DestinationType destination) {
        boolean stacked = width < 300;
        int itemWidth = width / (stacked ? 2 : 4);
        int secondRowY = stacked ? y + 22 : y;
        addTriggerCheckbox("manual", destination, BackupTrigger.MANUAL, x, y, itemWidth);
        addTriggerCheckbox("world_exit", destination, BackupTrigger.WORLD_EXIT,
                x + itemWidth, y, stacked ? width - itemWidth : itemWidth);
        addTriggerCheckbox("scheduled", destination, BackupTrigger.SCHEDULED,
                stacked ? x : x + itemWidth * 2, secondRowY, itemWidth)
                .setTooltip(Tooltip.create(Component.translatable(
                        "screen.worldarchive.settings.schedule_interval_tooltip")));
        EditBox interval = new EditBox(
                font,
                stacked ? x + itemWidth : x + itemWidth * 3,
                secondRowY,
                stacked ? width - itemWidth : width - itemWidth * 3,
                20,
                Component.translatable("screen.worldarchive.settings.schedule_interval"));
        interval.setMaxLength(5);
        interval.setValue(draft.scheduleInterval);
        interval.setHint(Component.translatable("screen.worldarchive.settings.minutes_hint"));
        addValidatedField(SettingsField.SCHEDULE_INTERVAL, interval, value -> draft.scheduleInterval = value);
    }

    private Checkbox addTriggerCheckbox(
            String key, DestinationType destination, BackupTrigger trigger, int x, int y, int width) {
        return addCheckbox("screen.worldarchive.settings." + key, draft.trigger(destination, trigger), x, y, width,
                enabled -> draft.setTrigger(destination, trigger, enabled));
    }

    private void addValidatedField(SettingsField field, EditBox box, Consumer<String> responder) {
        box.setResponder(updated -> {
            responder.accept(updated);
            refreshValidation();
        });
        box.active = !controlsLocked();
        validatedFields.put(field, box);
        addRenderableWidget(box);
    }

    EditBox addTextRow(
            String labelKey, String value, SettingsField field, int x, int y, int width, int maximumLength,
            Consumer<String> responder) {
        int labelWidth = Math.min(112, width / 3);
        Component label = Component.translatable(labelKey);
        addRenderableWidget(new StringWidget(x, y, labelWidth - 4, 20, label, font));
        EditBox box = new EditBox(font, x + labelWidth, y, width - labelWidth, 20, label);
        box.setMaxLength(maximumLength);
        box.setValue(value);
        addValidatedField(field, box, responder);
        return box;
    }

    // A path field with its Browse button; a folder that is not usable is shown greyed out.
    EditBox addFolderRow(
            String labelKey, SettingsField field, int x, int y, int width, int browseWidth, boolean usable,
            Supplier<String> value, Consumer<String> setter) {
        int maximumLength = field == SettingsField.WORLD_ZIP_DESTINATION ? 1024 : 2048;
        EditBox box = addTextRow(labelKey, value.get(), field, x, y, width - browseWidth - 4, maximumLength, setter);
        box.active = usable && !controlsLocked();
        String title = field == SettingsField.GIT_REPOSITORY ? "git_folder_title" : "zip_folder_title";
        Button browse = addButton(Component.translatable("screen.worldarchive.settings.browse"),
                x + width - browseWidth, y, browseWidth, usable && !controlsLocked(),
                () -> chooseFolder("screen.worldarchive.settings." + title, value, setter));
        if (usable) {
            browseButtons.add(browse);
        }
        return box;
    }

    // The fields are locked while the picker is open, so a typed change cannot race the choice.
    private void chooseFolder(String titleKey, Supplier<String> currentValue, Consumer<String> setter) {
        if (controlsLocked()) {
            return;
        }
        CompletableFuture<FolderSelectionResult> request = ClientSettingsAccess.pickFolder(
                Component.translatable(titleKey).getString(),
                SettingsDraft.parseAbsolute(currentValue.get()));
        pendingFolder = request;
        transientStatus = Component.translatable("screen.worldarchive.settings.folder_picker_opening");
        request.whenComplete((result, failure) -> minecraft.execute(() -> {
            if (pendingFolder != request) {
                return;
            }
            pendingFolder = null;
            FolderSelectionResult outcome = failure == null && result != null
                    ? result
                    : new FolderSelectionResult.Failed(Component.translatable(
                            "screen.worldarchive.settings.folder_picker_failed").getString());
            applyFolderSelection(outcome, setter);
        }));
        rebuildWidgets();
    }

    private void applyFolderSelection(FolderSelectionResult result, Consumer<String> setter) {
        transientStatus = switch (result) {
            case FolderSelectionResult.Selected selected -> {
                setter.accept(selected.path().toString());
                requestHealthProbe();
                yield Component.empty();
            }
            case FolderSelectionResult.Cancelled _ -> Component.empty();
            case FolderSelectionResult.Failed failed -> Component.literal(failed.message());
        };
        refreshValidation();
        rebuildIfShown();
    }

    private void restoreDefaults() {
        draft = draft.withDefaults();
        healthSnapshot = SettingsHealthSnapshot.unchecked(draft.probeRequest());
        transientStatus = Component.translatable("screen.worldarchive.settings.defaults_restored");
        refreshValidation();
        requestHealthProbe();
        rebuildWidgets();
    }

    private void save() {
        if (!canSave()) {
            return;
        }
        WorldArchiveConfig edited = validation.config().orElseThrow();
        CompletionStage<WorldArchiveConfig> request = settings.saveSettings(draft.changes(edited));
        pendingWrite = request;
        transientStatus = Component.translatable("screen.worldarchive.settings.saving");
        rebuildWidgets();
        request.whenComplete((_, failure) -> minecraft.execute(() -> {
            if (pendingWrite != request || closing) {
                return;
            }
            pendingWrite = null;
            if (failure == null) {
                closeToParent();
                return;
            }
            unreadable = settings.unreadable().orElse(null);
            transientStatus = Component.translatable(
                    "screen.worldarchive.settings.save_failed",
                    SafeText.from(failure, "the settings file could not be written", MESSAGE_LIMIT));
            rebuildIfShown();
        }));
    }

    private void refreshValidation() {
        if (loading || closing || unreadable != null) {
            return;
        }
        CompletableFuture<SettingsValidation> request = settings.validate(draft.copy());
        pendingValidation = request;
        request.whenComplete((result, failure) -> minecraft.execute(() -> {
            if (pendingValidation != request) {
                return;
            }
            pendingValidation = null;
            validation = failure == null && result != null
                    ? result
                    : SettingsValidation.invalid(
                            Map.of(SettingsField.DESTINATIONS, Component.translatable(
                                    "screen.worldarchive.settings.validation_failed").getString()),
                            Map.of());
            applyValidationState();
        }));
        refreshControls();
    }

    private void requestHealthProbe() {
        if (loading || closing || unreadable != null) {
            return;
        }
        CompletableFuture<SettingsHealthSnapshot> previous = pendingHealth;
        pendingHealth = null;
        if (previous != null) {
            previous.cancel(true);
        }
        SettingsHealthProbe.Request request = draft.probeRequest();
        healthSnapshot = SettingsHealthSnapshot.unchecked(request);
        CompletableFuture<SettingsHealthSnapshot> probe = ClientSettingsAccess.probeHealth(healthProbe, request);
        pendingHealth = probe;
        probe.whenComplete((result, failure) -> minecraft.execute(() -> {
            if (pendingHealth != probe) {
                return;
            }
            pendingHealth = null;
            healthSnapshot = failure == null && result != null
                    ? result
                    : SettingsHealthSnapshot.unavailable(
                            request,
                            Component.translatable("screen.worldarchive.settings.health_failed").getString());
            refreshControls();
        }));
        refreshControls();
    }

    private void applyValidationState() {
        validatedFields.forEach((field, box) -> {
            boolean worldField =
                    field == SettingsField.WORLD_REMOTE_URL || field == SettingsField.WORLD_ZIP_DESTINATION;
            Optional<String> issue = worldField
                    ? validation.issue(worldsPage.selectedWorld(), field)
                    : validation.issue(field);
            box.setTextColor(issue.isPresent() ? ERROR_TEXT_COLOR : FIELD_TEXT_COLOR);
            box.setTooltip(issue
                    .map(message -> Tooltip.create(Component.literal(message)))
                    .orElseGet(() -> SettingsStatusPresenter.defaultTooltip(field)));
        });
        worldsPage.refreshWorldMarks();
        refreshControls();
    }

    private void refreshControls() {
        if (saveButton != null) {
            saveButton.active = canSave();
        }
        browseButtons.forEach(button -> button.active = !controlsLocked());
        if (statusWidget != null && unreadable == null) {
            updateStatusWidget();
        }
    }

    private void updateStatusWidget() {
        SettingsStatusPresenter.Status status = currentStatus();
        statusWidget.setMessage(status.visible());
        statusWidget.setTooltip(status.detail().getString().equals(status.visible().getString())
                ? null
                : Tooltip.create(status.detail()));
    }

    private SettingsStatusPresenter.Status currentStatus() {
        return SettingsStatusPresenter.status(page, busyKey(), transientStatus, validation, healthSnapshot,
                draft.base().worlds().size(), settings.notices());
    }

    private Optional<String> busyKey() {
        if (loading) {
            return Optional.of("screen.worldarchive.settings.loading");
        }
        if (pendingWrite != null) {
            return Optional.of("screen.worldarchive.settings.saving");
        }
        if (pendingValidation != null) {
            return Optional.of("screen.worldarchive.settings.validating");
        }
        return pendingHealth != null
                ? Optional.of("screen.worldarchive.settings.health_checking")
                : Optional.empty();
    }

    boolean controlsLocked() {
        return loading || pendingWrite != null || pendingFolder != null || unreadable != null;
    }

    // Health is only a warning: an offline or unwritable folder does not stop a save.
    private boolean canSave() {
        return validation.isValid() && !controlsLocked() && pendingValidation == null;
    }

    // Each field is cleared before its request is cancelled, so the request's callback sees itself as stale.
    private void cancelAsyncRequests() {
        List<CompletableFuture<?>> requests = Stream.<CompletableFuture<?>>of(
                pendingHealth, pendingValidation, pendingFolder).filter(Objects::nonNull).toList();
        pendingHealth = null;
        pendingValidation = null;
        pendingFolder = null;
        requests.forEach(request -> request.cancel(true));
    }

    private void rebuildIfShown() {
        if (minecraft.gui.screen() == this) {
            rebuildWidgets();
        }
    }

    private void closeToParent() {
        if (closing) {
            return;
        }
        closing = true;
        cancelAsyncRequests();
        minecraft.setScreenAndShow(parent);
    }

    @Override
    public void onClose() {
        if (pendingWrite == null) {
            closeToParent();
        }
    }

    @Override
    public Component getNarrationMessage() {
        Component status = unreadable != null
                ? SettingsStatusPresenter.unreadable(unreadable)
                : currentStatus().visible();
        return title.copy().append(". ").append(status);
    }
}
