package dev.ishaanko.worldarchive.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Opens a world the way Minecraft does. As a child JVM it says whether that worked, then holds the world open. */
public final class WorldOpener {
    private WorldOpener() {
    }

    /** Argument: the world folder. */
    public static void main(String[] arguments) throws Exception {
        FileChannel lock = open(Path.of(arguments[0]));
        System.out.println(lock == null ? "refused" : "opened");
        System.out.flush();
        if (lock != null) {
            Thread.sleep(Long.MAX_VALUE);
        }
    }

    /** @return the channel that holds the lock, or null when another process has the world open */
    static FileChannel open(Path world) throws IOException {
        FileChannel channel = FileChannel.open(
                world.resolve("session.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        channel.write(StandardCharsets.UTF_8.encode("\u2603"));
        channel.force(true);
        if (channel.tryLock() == null) {
            channel.close();
            return null;
        }
        return channel;
    }
}
