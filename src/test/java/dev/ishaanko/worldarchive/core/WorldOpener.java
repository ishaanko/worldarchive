package dev.ishaanko.worldarchive.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Opens a world the way Minecraft does: it writes the lock file first, and locks it afterwards. */
public final class WorldOpener {
    private WorldOpener() {
    }

    /** A child JVM that says "written", locks after a line of input, says how that went, and holds the world open. */
    public static void main(String[] arguments) throws Exception {
        FileChannel channel;
        try {
            channel = write(Path.of(arguments[0]));
        } catch (IOException exception) {
            // Windows refuses even the write while another process holds the lock.
            System.out.println("refused");
            return;
        }
        System.out.println("written");
        System.in.read();
        System.out.println(channel.tryLock() == null ? "refused" : "opened");
        Thread.sleep(Long.MAX_VALUE);
    }

    static FileChannel write(Path world) throws IOException {
        FileChannel channel = FileChannel.open(
                world.resolve("session.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        channel.write(StandardCharsets.UTF_8.encode("\u2603"));
        channel.force(true);
        return channel;
    }
}
