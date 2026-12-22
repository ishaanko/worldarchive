package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.recovery.RestoredWorldMetadataFinalizer;
import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.validation.ContentValidationException;

/** Renames a restored world through Minecraft's own level-storage validation. */
final class MinecraftRestoredWorldMetadataFinalizer implements RestoredWorldMetadataFinalizer {
    @Override
    public void finalizeDisplayName(Path worldDirectory, String displayName) throws IOException {
        Path world = worldDirectory.toAbsolutePath().normalize();
        LevelStorageSource storage = LevelStorageSource.createDefault(world.getParent());
        try (LevelStorageSource.LevelStorageAccess access =
                storage.validateAndCreateAccess(world.getFileName().toString())) {
            access.renameLevel(displayName);
        } catch (ContentValidationException exception) {
            throw new IOException("Minecraft rejected restored world content", exception);
        }
    }
}
