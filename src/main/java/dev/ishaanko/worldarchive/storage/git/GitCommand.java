package dev.ishaanko.worldarchive.storage.git;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public record GitCommand(
        List<String> arguments,
        Path workingDirectory,
        Map<String, String> environment,
        Input standardInput,
        Optional<Duration> idleTimeout,
        boolean lfsUpload,
        int maximumOutputBytes) {
    @FunctionalInterface
    public interface Input {
        Input NONE = _ -> {
        };

        void writeTo(OutputStream output) throws IOException;

        static Input of(byte[] bytes) {
            return output -> output.write(bytes);
        }

        static Input utf8(String text) {
            return of(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
