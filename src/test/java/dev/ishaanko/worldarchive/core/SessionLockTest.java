package dev.ishaanko.worldarchive.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.CaptureProgressListener;
import dev.ishaanko.worldarchive.model.WorldId;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A second game window on the same saves folder, run in a child JVM because file locks belong to a process. */
final class SessionLockTest {
    @TempDir
    Path temporaryDirectory;
    private Path world;
    private Process otherWindow;
    private BufferedReader otherOutput;

    @BeforeEach
    void createWorld() throws IOException {
        world = Files.createDirectory(temporaryDirectory.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "level");
    }

    @AfterEach
    void closeOtherWindow() throws InterruptedException {
        if (otherWindow != null) {
            otherWindow.destroyForcibly().waitFor();
        }
    }

    @Test
    void aWorldOpenInAnotherWindowIsRefusedUntilItIsClosedThere() throws Exception {
        assertEquals("opened", openInAnotherWindow());
        FileTime opened = Files.getLastModifiedTime(world.resolve("session.lock"));

        assertOpenElsewhere(assertThrows(IOException.class, () -> capture(SourceCaptureObserver.NONE)));

        closeOtherWindow();
        capture(SourceCaptureObserver.NONE).close();
        assertEquals(opened, Files.getLastModifiedTime(world.resolve("session.lock")));
    }

    @Test
    void aWorldThatAnotherWindowOpensDuringTheCopyIsRefused() throws Exception {
        assertOpenElsewhere(assertThrows(IOException.class, () -> capture(duringTheCopy(this::openInAnotherWindow))));
    }

    @Test
    void aWorldThatAnotherWindowIsAboutToLockWhenTheCopyStartsIsRefused() throws Exception {
        assertEquals("written", writeLockFileInAnotherWindow());

        assertOpenElsewhere(assertThrows(IOException.class, () -> capture(duringTheCopy(this::lockInAnotherWindow))));
    }

    @Test
    void aWorldThatThisGameOpensDuringTheCopyIsCapturedAndStaysLocked() throws Exception {
        capture(SourceCaptureObserver.NONE).close();
        assertFalse(Files.exists(world.resolve("session.lock")));
        AtomicReference<FileChannel> ours = new AtomicReference<>();

        capture(duringTheCopy(() -> {
            ours.set(WorldOpener.write(world));
            ours.get().lock();
            return "opened";
        })).close();

        try (FileChannel held = ours.get()) {
            capture(SourceCaptureObserver.NONE).close();
            assertTrue(held.isOpen());
            assertEquals("refused", openInAnotherWindow());
        }
    }

    private static void assertOpenElsewhere(IOException refused) {
        assertEquals("This world is open in another game window. Close it there, then try again.", refused.getMessage());
    }

    private CapturedBackup capture(SourceCaptureObserver observer) throws IOException, InterruptedException {
        CreateBackupRequest request = new CreateBackupRequest(
                WorldId.create(), world, "World", Optional.empty(), BackupTrigger.MANUAL);
        FileSystemBackupCaptureFactory factory = new FileSystemBackupCaptureFactory(
                temporaryDirectory.resolve("captures"), Optional.empty(), observer);
        return factory.capture(request, WorldSaver.CLOSED_WORLD, factory.markCopying(world), BackupId.create(),
                Instant.now(), Optional.empty(), CaptureProgressListener.NO_OP);
    }

    private SourceCaptureObserver duringTheCopy(Opening opening) {
        return new SourceCaptureObserver() {
            @Override
            public void afterFileCopy(Path relativePath) throws IOException {
                assertEquals("opened", opening.open());
            }
        };
    }

    private String openInAnotherWindow() throws IOException {
        String written = writeLockFileInAnotherWindow();
        return written.equals("written") ? lockInAnotherWindow() : written;
    }

    private String writeLockFileInAnotherWindow() throws IOException {
        otherWindow = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                WorldOpener.class.getName(),
                world.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        otherOutput = new BufferedReader(new InputStreamReader(otherWindow.getInputStream(), StandardCharsets.UTF_8));
        return otherOutput.readLine();
    }

    private String lockInAnotherWindow() throws IOException {
        otherWindow.getOutputStream().write('\n');
        otherWindow.getOutputStream().flush();
        return otherOutput.readLine();
    }

    @FunctionalInterface
    private interface Opening {
        String open() throws IOException;
    }
}
