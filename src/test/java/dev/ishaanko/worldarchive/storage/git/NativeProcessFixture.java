package dev.ishaanko.worldarchive.storage.git;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/** A separate JVM that the runner tests start in place of Git. */
public final class NativeProcessFixture {
    private NativeProcessFixture() {
    }

    public static void main(String[] arguments) throws Exception {
        switch (arguments[0]) {
            case "output" -> System.out.print(arguments[1].repeat(Integer.parseInt(arguments[2])));
            case "environment" -> System.out.print(System.getenv(arguments[1]));
            case "sleep" -> Thread.sleep(Long.parseLong(arguments[1]));
            case "ticks" -> ticks(Integer.parseInt(arguments[1]), Long.parseLong(arguments[2]));
            case "lfs-moving" -> lfsUpload(Integer.parseInt(arguments[1]), Long.parseLong(arguments[2]), true);
            case "lfs-retrying" -> lfsUpload(Integer.parseInt(arguments[1]), Long.parseLong(arguments[2]), false);
            case "lfs-download" -> lfsDownload(Integer.parseInt(arguments[1]), Long.parseLong(arguments[2]),
                    Integer.parseInt(arguments[3]));
            case "fail" -> fail(arguments[1], arguments[2]);
            case "spawn-inherited" -> spawnInherited(arguments);
            default -> throw new IllegalArgumentException("Unknown fixture operation");
        }
    }

    /** Prints one dot per interval, like Git's progress output during a long transfer. */
    private static void ticks(int count, long intervalMillis) throws InterruptedException {
        for (int tick = 0; tick < count; tick++) {
            System.err.print('.');
            System.err.flush();
            Thread.sleep(intervalMillis);
        }
    }

    /**
     * What Git LFS writes while one object moves slowly, or while it starts each new object again and again on a dead
     * connection after it sent older versions of the same files.
     */
    private static void lfsUpload(int steps, long intervalMillis, boolean moving) throws Exception {
        Path transfers = Path.of(System.getenv("GIT_LFS_PROGRESS"));
        String cutLine = "4/262144 data/my big map.dat\n";
        append(transfers, cutLine);
        for (int step = 1; step <= steps; step++) {
            append(transfers, "upload 1/40 4096/4096 data/big map" + step + ".dat\n");
        }
        for (int step = 1; step <= steps; step++) {
            String retried = "data/big map" + (step + 1) / 2 + ".dat\n";
            append(transfers, moving
                    ? "upload 20/40 " + step * 32_768 + "/8388608 data/big map.dat\n"
                    : "upload 20/40 32768/8388608 " + retried);
            System.out.print("Uploading LFS objects:  48% (19/40), " + step + " MB | 98 KB/s      \r");
            System.out.flush();
            Thread.sleep(intervalMillis);
            if (!moving) {
                append(transfers, "upload 20/40 0/8388608 " + retried);
            }
        }
    }

    /** What Git LFS writes while one object arrives slowly, or with 0 bytes while it only starts it again and again. */
    private static void lfsDownload(int steps, long intervalMillis, int bytes) throws InterruptedException {
        for (int step = 1; step <= steps; step++) {
            System.out.print("Downloading LFS objects:   0% (0/1), " + step * bytes / 1_000 + " KB | 20 KB/s      \r");
            System.out.flush();
            Thread.sleep(intervalMillis);
        }
    }

    private static void append(Path file, String text) throws IOException {
        Files.writeString(file, text, StandardOpenOption.APPEND);
    }

    /** Writes some output, then an error, and exits the way Git does after a fatal error. */
    private static void fail(String output, String error) {
        System.out.print(output);
        System.out.flush();
        System.err.print(error);
        System.err.flush();
        System.exit(128);
    }

    /** Starts a sleeping child that shares this process's output, then sleeps itself. */
    private static void spawnInherited(String[] arguments) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java");
        Process child = new ProcessBuilder(List.of(
                        java.toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        NativeProcessFixture.class.getName(),
                        "sleep",
                        arguments[2]))
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        Files.writeString(Path.of(arguments[1]), Long.toString(child.pid()));
        Thread.sleep(Long.parseLong(arguments[3]));
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").startsWith("Windows");
    }
}
