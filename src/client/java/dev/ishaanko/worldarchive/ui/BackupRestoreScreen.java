package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import dev.ishaanko.worldarchive.core.RestoreBackupResult;
import dev.ishaanko.worldarchive.ui.model.BackupRow;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import dev.ishaanko.worldarchive.ui.model.GameVersionNotice;
import dev.ishaanko.worldarchive.ui.model.RestoreChoice;
import dev.ishaanko.worldarchive.ui.model.RestoreName;
import dev.ishaanko.worldarchive.ui.model.ScreenGeometry;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/**
 * Asks for the folder name of the new world copy and whether to play it. A restore never replaces the world the backup
 * came from.
 */
final class BackupRestoreScreen extends ColumnScreen {
    private final Screen selectWorldParent;
    private final BackupWorldContext world;
    private final BackupRow row;
    private final BackupClientFacade facade;
    private String restoredName;
    private Button selectButton;
    private Button playButton;
    private StringWidget validation;
    private EditBox nameBox;

    BackupRestoreScreen(
            Screen parent,
            Screen selectWorldParent,
            BackupWorldContext world,
            BackupRow row,
            BackupClientFacade facade) {
        super(Component.translatable("screen.worldarchive.restore.title"), parent, 180, 430, 24);
        this.selectWorldParent = selectWorldParent;
        this.world = world;
        this.row = row;
        this.facade = facade;
        restoredName = RestoreName.suggest(world.displayName(), world.storageName(),
                LocalDate.ofInstant(row.createdAt(), ZoneId.systemDefault()));
    }

    @Override
    protected void init() {
        int top = ScreenGeometry.anchorMiddle(12, height, -100);
        addTitle(top);
        MultiLineTextWidget backup = addRenderableOnly(centeredText(
                Component.literal(BackupRowText.title(row)).withStyle(ChatFormatting.WHITE), top + 22));
        MultiLineTextWidget explanation = addRenderableOnly(centeredText(
                Component.translatable("screen.worldarchive.restore.explanation"),
                backup.getY() + backup.getHeight() + 4));
        GameVersionNotice notice = GameVersionNotice.of(row.gameVersion(), facade.runningGameVersion());
        MultiLineTextWidget version = addRenderableOnly(centeredText(
                Component.literal(notice.message()).withStyle(switch (notice.level()) {
                    case DOWNGRADE -> ChatFormatting.RED;
                    case UPGRADE -> ChatFormatting.YELLOW;
                    case MATCHED, UNKNOWN -> ChatFormatting.GRAY;
                }),
                explanation.getY() + explanation.getHeight() + 6));

        int nameTop = version.getY() + version.getHeight() + 9;
        Component hint = Component.translatable("screen.worldarchive.restore.name_hint");
        nameBox = new EditBox(font, left(), nameTop, contentWidth(), 20, hint);
        nameBox.setMaxLength(RestoreBackupRequest.MAXIMUM_NAME_LENGTH);
        nameBox.setValue(restoredName);
        nameBox.setHint(hint);
        nameBox.setResponder(value -> {
            restoredName = value;
            updateValidation();
        });
        addRenderableWidget(nameBox);

        validation = addLine(Component.empty(), nameTop + 23, 18);
        selectButton = Widgets.button(Component.translatable("screen.worldarchive.restore.restore"),
                () -> choose(RestoreChoice.SELECT));
        playButton = Widgets.button(Component.translatable("screen.worldarchive.restore.restore_and_play"),
                () -> choose(RestoreChoice.PLAY));
        addButtonRow(nameTop + 49,
                List.of(selectButton, playButton, Widgets.button(CommonComponents.GUI_CANCEL, this::onClose)));
        updateValidation();
        setInitialFocus(nameBox);
    }

    private void updateValidation() {
        Optional<RestoreName.Problem> problem = RestoreName.check(restoredName, world.storageName());
        selectButton.active = problem.isEmpty();
        playButton.active = problem.isEmpty();
        validation.setMessage(problem
                .map(value -> Component.translatable(value.key()).withStyle(ChatFormatting.RED))
                .orElseGet(() -> Component.translatable("screen.worldarchive.restore.returns_to_list")
                        .withStyle(ChatFormatting.GRAY)));
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.isConfirmation() && getFocused() == nameBox) {
            choose(RestoreChoice.SELECT);
            return true;
        }
        return super.keyPressed(event);
    }

    private void choose(RestoreChoice choice) {
        if (RestoreName.check(restoredName, world.storageName()).isPresent()) {
            return;
        }
        RestoreBackupRequest request = new RestoreBackupRequest(row.backupId(), world.worldsDirectory(), restoredName);
        MutableComponent prompt = Component.translatable(
                "screen.worldarchive.restore.prompt", BackupRowText.title(row), restoredName);
        if (minecraft.level != null || minecraft.hasSingleplayerServer()) {
            // The runtime leaves the running world before it shows or opens the restored copy.
            prompt.append("\n").append(Component.translatable("screen.worldarchive.restore.leaves_world"));
        }
        show(new BackupConfirmationScreen(
                this,
                Component.translatable("screen.worldarchive.restore.confirm_title"),
                prompt,
                Component.translatable("screen.worldarchive.restore.restore"),
                () -> show(BackupOperationScreen.restore(
                        parent,
                        Component.translatable("screen.worldarchive.restore.running"),
                        listener -> facade.backupService().restoreBackup(request, listener),
                        result -> finishRestore(choice, result)))));
    }

    private void finishRestore(RestoreChoice choice, RestoreBackupResult result) {
        Runnable next = switch (choice) {
            case SELECT -> () -> facade.selectRestoredWorld(selectWorldParent, result);
            case PLAY -> () -> facade.playRestoredWorld(selectWorldParent, result);
        };
        next.run();
    }
}
