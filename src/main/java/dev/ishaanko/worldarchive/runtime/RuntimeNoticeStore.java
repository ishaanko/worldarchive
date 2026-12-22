package dev.ishaanko.worldarchive.runtime;

import dev.ishaanko.worldarchive.support.AtomicFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/** Keeps one notice for the next start, because the game closed before the player could see it. */
public final class RuntimeNoticeStore {
    private static final int MAXIMUM_BYTES = 1_024;

    private final Path file;

    public RuntimeNoticeStore(Path file) {
        this.file = file.toAbsolutePath().normalize();
    }

    /** A notice that was not shown yet is never replaced. */
    public synchronized void keep(Notice notice) throws IOException {
        if (read().isPresent()) {
            return;
        }
        String text = String.join("\n", notice.severity().name(), notice.key(), String.join("\n", notice.arguments()));
        AtomicFiles.writeUtf8(file, text + "\n", MAXIMUM_BYTES);
    }

    /**
     * Forgets the notice only after {@code display} returned. A file this version cannot read, such as the plain
     * text notice of WorldArchive 0.3.9, is removed.
     */
    public synchronized void showKept(Consumer<Notice> display) throws IOException {
        read().ifPresent(display);
        Files.deleteIfExists(file);
    }

    private Optional<Notice> read() throws IOException {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        List<String> lines = Arrays.asList(AtomicFiles.readUtf8(file, MAXIMUM_BYTES).split("\n", -1));
        if (lines.size() < 3) {
            return Optional.empty();
        }
        try {
            Notice.Severity severity = Notice.Severity.valueOf(lines.get(0));
            List<String> arguments = lines.subList(2, lines.size()).stream().filter(line -> !line.isEmpty()).toList();
            return Optional.of(new Notice(severity, lines.get(1), arguments));
        } catch (IllegalArgumentException damaged) {
            return Optional.empty();
        }
    }
}
