package dev.ishaanko.worldarchive.ui;

import dev.ishaanko.worldarchive.model.SafeText;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

final class FailureMessages {
    private static final int MAXIMUM_LENGTH = 240;

    private FailureMessages() {
    }

    static String text(Throwable failure) {
        return SafeText.from(failure, SafeText.unwrap(failure).getClass().getSimpleName(), MAXIMUM_LENGTH);
    }

    static Component status(Throwable failure) {
        return Component.literal(text(failure)).withStyle(ChatFormatting.RED);
    }
}
