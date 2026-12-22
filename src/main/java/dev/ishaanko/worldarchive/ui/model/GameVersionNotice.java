package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.GameVersionStamp;
import java.util.Optional;

/** What the restore screen says about the Minecraft version a backup was made with. */
public record GameVersionNotice(Level level, String message) {
    public enum Level {
        UNKNOWN,
        MATCHED,
        /** Minecraft upgrades the restored copy when it opens. */
        UPGRADE,
        /** The backup is newer than the running game; the copy may not open. */
        DOWNGRADE
    }

    public static GameVersionNotice of(Optional<GameVersionStamp> backup, Optional<GameVersionStamp> running) {
        if (backup.isEmpty()) {
            return new GameVersionNotice(
                    Level.UNKNOWN, "Recorded before version tracking; its Minecraft version is unknown.");
        }
        GameVersionStamp stamp = backup.get();
        String made = "Made with Minecraft " + stamp.displayName();
        if (running.isEmpty()) {
            return new GameVersionNotice(Level.UNKNOWN, made + ".");
        }
        GameVersionStamp current = running.get();
        if (stamp.isSameDataVersionAs(current)) {
            return new GameVersionNotice(Level.MATCHED, made + ".");
        }
        if (stamp.isOlderThan(current)) {
            return new GameVersionNotice(Level.UPGRADE, made + ". Minecraft will upgrade the restored copy to "
                    + current.displayName() + " when you open it.");
        }
        return new GameVersionNotice(Level.DOWNGRADE, made + ", which is newer than " + current.displayName()
                + ". The restored copy may not open in this version.");
    }
}
