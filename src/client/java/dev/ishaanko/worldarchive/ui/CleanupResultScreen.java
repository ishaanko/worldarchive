package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.storage.management.CleanupPlan;
import dev.ishaanko.worldarchive.storage.management.CleanupResult;
import dev.ishaanko.worldarchive.ui.model.BackupText;
import dev.ishaanko.worldarchive.ui.model.BackupWorldContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** What a cleanup did: the space it freed, what it could not delete and why, or why it failed as a whole. */
final class CleanupResultScreen extends ColumnScreen {
    private static final int MAXIMUM_NAMED = 5;
    private static final int REASON_LIMIT = 160;

    private final BackupWorldContext world;
    private final Component message;

    private CleanupResultScreen(Screen parent, BackupWorldContext world, Component message) {
        super(Component.translatable("screen.worldarchive.cleanup.result_title"), parent, 220, 420, 24);
        this.world = world;
        this.message = message;
    }

    static CleanupResultScreen succeeded(
            Screen parent, BackupWorldContext world, CleanupPlan plan, CleanupResult result) {
        List<Component> lines = new ArrayList<>();
        lines.add(Component.translatable(
                        "screen.worldarchive.cleanup.freed",
                        BackupText.bytes(result.reclaimedBytes()),
                        BackupText.bytes(result.bytesAfter()))
                .withStyle(result.failures().isEmpty() ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
        if (!result.failures().isEmpty()) {
            lines.add(Component.translatable("screen.worldarchive.cleanup.kept", result.failures().size())
                    .withStyle(ChatFormatting.YELLOW));
            List<Map.Entry<BackupId, String>> kept = List.copyOf(result.failures().entrySet());
            kept.stream().limit(MAXIMUM_NAMED).forEach(failure -> lines.add(Component.literal(
                    name(plan, failure.getKey()) + BackupText.SEPARATOR
                            + SafeText.clean(failure.getValue(), REASON_LIMIT))));
            if (kept.size() > MAXIMUM_NAMED) {
                lines.add(Component.translatable("screen.worldarchive.delete.more", kept.size() - MAXIMUM_NAMED));
            }
        }
        result.warning().ifPresent(warning -> lines.add(
                Component.literal(SafeText.clean(warning, REASON_LIMIT)).withStyle(ChatFormatting.YELLOW)));
        return new CleanupResultScreen(parent, world, CommonComponents.joinLines(lines));
    }

    static CleanupResultScreen failed(Screen parent, BackupWorldContext world, Throwable failure) {
        return new CleanupResultScreen(parent, world, FailureMessages.status(failure));
    }

    private static String name(CleanupPlan plan, BackupId backupId) {
        return plan.items().stream()
                .filter(item -> item.backupId().equals(backupId))
                .findFirst()
                .map(item -> BackupText.name(item.createdAt(), item.label()))
                .orElseGet(backupId::toString);
    }

    @Override
    protected void init() {
        addTitle(18);
        addText(message, 54, 12);
        addButton(Component.translatable("screen.worldarchive.cleanup.back_to", world.displayName()),
                left(), height - 34, contentWidth(), this::onClose);
    }
}
