package dev.ishaanko.worldarchive.support;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.condition.OS;

/** A script that a test writes and Git runs. */
public final class ShellScript {
    private ShellScript() {
    }

    /**
     * Linux runs no file that a process still has open for writing ("Text file busy"). A process that another test
     * starts at that moment takes over the files that this one has open, so another process writes the script.
     */
    public static Path write(Path file, String commands) throws IOException, InterruptedException {
        Files.createDirectories(file.getParent());
        String script = "#!/bin/sh\n" + commands + "\n";
        if (OS.WINDOWS.isCurrentOs()) {
            return Files.writeString(file, script);
        }
        Process writer = new ProcessBuilder("/bin/sh", "-c", "cat > \"$1\" && chmod +x \"$1\"", "sh", file.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        try (OutputStream input = writer.getOutputStream()) {
            input.write(script.getBytes(StandardCharsets.UTF_8));
        }
        if (writer.waitFor() != 0) {
            throw new IOException("The script could not be written: " + file);
        }
        return file;
    }
}
