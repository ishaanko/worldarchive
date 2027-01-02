package dev.ishaanko.worldarchive.storage.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** How the runner starts, feeds, limits, reads and stops real processes. */
class SystemGitCommandRunnerTest {
    // Not the temporary folder: Windows cannot delete the folder of a process until some time after it was killed.
    private static final Path WORKING_FOLDER = Path.of(System.getProperty("java.io.tmpdir"));

    @TempDir
    Path temporaryDirectory;

    private final SystemGitCommandRunner runner = new SystemGitCommandRunner();

    @Test
    void aSilentCommandStopsAtItsIdleLimitWhileOneThatReportsProgressRuns() throws Exception {
        Duration idle = Duration.ofMillis(600);
        GitCommand silent = command(List.of("sleep", "20000"), Optional.of(idle), GitCommand.Input.NONE);
        GitCommand notReading = command(List.of("sleep", "20000"), Optional.of(idle), GitCommand.Input.of(new byte[4_000_000]));
        GitCommand reporting = command(List.of("ticks", "8", "250"), Optional.of(idle), GitCommand.Input.NONE);
        long started = System.nanoTime();

        assertThrows(GitCommandTimeoutException.class, () -> runner.run(silent));
        assertThrows(GitCommandTimeoutException.class, () -> runner.run(notReading));
        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(8)) < 0);
        assertTrue(runner.run(reporting).successful(), "two seconds of progress outlast a 0.6 second idle limit");
    }

    @Test
    void anLfsObjectThatKeepsMovingOutlastsTheIdleLimitAndOneThatOnlyStartsAgainDoesNot() throws Exception {
        Duration idle = Duration.ofSeconds(1);
        GitCommand moving = lfsUpload(List.of("lfs-moving", "15", "200"), Optional.of(idle));
        GitCommand retrying = lfsUpload(List.of("lfs-retrying", "15", "200"), Optional.of(idle));

        assertTrue(runner.run(moving).successful(), "three seconds of one slow object outlast a 1 second idle limit");
        assertThrows(GitCommandTimeoutException.class, () -> runner.run(retrying));
    }

    /** A dead download therefore has no short limit: it ends when Git LFS gives up by itself. */
    @Test
    void anLfsDownloadOutlastsTheIdleLimitWhileItWritesAnything() throws Exception {
        Duration idle = Duration.ofSeconds(1);
        GitCommand slow =
                command(List.of("lfs-download", "15", "200", "20000"), Optional.of(idle), GitCommand.Input.NONE);
        GitCommand dead = command(List.of("lfs-download", "15", "200", "0"), Optional.of(idle), GitCommand.Input.NONE);

        assertTrue(runner.run(slow).successful(), "three seconds of one slow object outlast a 1 second idle limit");
        assertTrue(runner.run(dead).successful(), "Git LFS ended the download, not the limit");
    }

    /** Git LFS flushes that file to disk after every line, which made imports a third slower on an SSD. */
    @Test
    void onlyAnLfsUploadWritesTheProgressFileOfGitLfs() throws Exception {
        List<String> variable = List.of("environment", "GIT_LFS_PROGRESS");

        assertEquals("null", runner.run(command(variable, Optional.empty(), GitCommand.Input.NONE)).standardOutput());
        assertNotEquals("null", runner.run(lfsUpload(variable, Optional.empty())).standardOutput());
    }

    @Test
    void interruptionStopsTheCommandAndTheProcessesItStarted() throws Exception {
        Path childPid = temporaryDirectory.resolve("child.pid");
        GitCommand command = command(
                List.of("spawn-inherited", childPid.toString(), "20000", "20000"), Optional.empty(), GitCommand.Input.NONE);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = Thread.ofPlatform().start(() -> {
            try {
                runner.run(command);
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        });
        waitFor(childPid);

        worker.interrupt();
        worker.join(5_000);

        assertFalse(worker.isAlive());
        assertInstanceOf(InterruptedException.class, failure.get());
        assertEventuallyDead(Long.parseLong(Files.readString(childPid)));
    }

    @Test
    void interruptionStopsAStreamedCommandWhileItsReaderWaitsForOutput() throws Exception {
        Path childPid = temporaryDirectory.resolve("streamed-child.pid");
        GitCommand command = command(
                List.of("spawn-inherited", childPid.toString(), "20000", "20000"), Optional.empty(), GitCommand.Input.NONE);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                runner.stream(command, output -> output.readAllBytes());
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        });
        waitFor(childPid);

        worker.interrupt();
        worker.join(5_000);

        assertFalse(worker.isAlive(), "a cancel must not wait for the silent command to end");
        assertInstanceOf(InterruptedException.class, failure.get());
        assertEventuallyDead(Long.parseLong(Files.readString(childPid)));
    }

    /**
     * Each cancel comes a little later after the start, so some come just as Git starts its helper. A cancel stops the
     * sleep before its shell, so the shell writes only after a sleep that was not stopped.
     */
    @Test
    void aCancelWhileGitStartsAHelperLeavesNoHelperRunning() throws Exception {
        Path survivors = temporaryDirectory.resolve("survivors");
        GitCommand command = new GitCommand(
                List.of("git", "-c", "alias.helper=!(sleep 4 && echo helper >> '"
                        + survivors.toString().replace('\\', '/') + "') & wait", "helper"),
                WORKING_FOLDER, Map.of(), GitCommand.Input.NONE, Optional.empty(), false, 4_096);
        List<Future<Throwable>> ends = new ArrayList<>();
        try (ExecutorService cancels = Executors.newFixedThreadPool(4)) {
            for (int cancel = 0; cancel < 100; cancel++) {
                Duration delay = Duration.ofNanos(10_000L * cancel * cancel);
                ends.add(cancels.submit(() -> {
                    FutureTask<GitCommandResult> run = new FutureTask<>(() -> runner.run(command));
                    Thread worker = Thread.ofPlatform().start(run);
                    Thread.sleep(delay);
                    worker.interrupt();
                    return assertThrows(ExecutionException.class, () -> run.get(5, TimeUnit.SECONDS)).getCause();
                }));
            }
        }
        for (Future<Throwable> end : ends) {
            assertInstanceOf(InterruptedException.class, end.get());
        }

        Thread.sleep(5_000);

        assertFalse(Files.exists(survivors), "helpers went on after the cancel");
    }

    /** Elsewhere than on Windows, a copy of the shell can be Git Credential Manager and its launcher. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theBrowserThatGitCredentialManagerStartedStaysOpenWhenTheCommandIsStopped() throws Exception {
        Path manager = temporaryDirectory.resolve("git-credential-manager");
        // Another process writes the copy, for the reason in ShellScript.
        assertEquals(0, new ProcessBuilder("cp", "/bin/bash", manager.toString()).start().waitFor());
        Path pids = temporaryDirectory.resolve("pids");
        Path script = Files.writeString(temporaryDirectory.resolve("manager.sh"),
                "sleep 20 & echo $$ $! > \"$1\"; wait");
        GitCommand command = new GitCommand(
                List.of(manager.toString(), "-c", "\"$0\" \"$1\" \"$2\"; true",
                        manager.toString(), script.toString(), pids.toString()),
                WORKING_FOLDER, Map.of(), GitCommand.Input.NONE, Optional.of(Duration.ofMillis(600)), false, 4_096);

        assertThrows(GitCommandTimeoutException.class, () -> runner.run(command));

        String[] started = Files.readString(pids).strip().split(" ");
        ProcessHandle browser = ProcessHandle.of(Long.parseLong(started[1])).orElseThrow();
        try {
            assertEventuallyDead(Long.parseLong(started[0]));
            assertTrue(browser.isAlive());
        } finally {
            browser.destroyForcibly();
        }
    }

    @Test
    void aProcessThatKeepsTheOutputOpenNeverHoldsBackAFinishedCommand() throws Exception {
        Path childPid = temporaryDirectory.resolve("orphan.pid");
        GitCommand command = command(
                List.of("spawn-inherited", childPid.toString(), "20000", "10"), Optional.empty(), GitCommand.Input.NONE);
        long started = System.nanoTime();
        try {
            assertTrue(runner.run(command).successful());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(10)) < 0);
        } finally {
            ProcessHandle.of(Long.parseLong(Files.readString(childPid))).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    @Test
    void commandsNeverPromptAndSetOnlyWorldArchivesOwnGitVariables() throws Exception {
        assertEquals("0", environment("GIT_TERMINAL_PROMPT", Map.of()));
        assertEquals("Never", environment("GCM_INTERACTIVE", Map.of()));
        assertEquals("1", environment("GIT_LFS_FORCE_PROGRESS", Map.of("GIT_LFS_FORCE_PROGRESS", "1")));
        assertThrows(IllegalArgumentException.class, () -> environment("GIT_DIR", Map.of("GIT_DIR", "/elsewhere")));
        assertThrows(IllegalArgumentException.class,
                () -> environment("GIT_TERMINAL_PROMPT", Map.of("GIT_TERMINAL_PROMPT", "1")));
    }

    /** Linux has a Git in /usr/bin too, so this fails there as well when the folder is not left out. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void onAMacGitIsNeverTheStubThatOpensAnInstallDialog() throws Exception {
        Path tools = Files.createDirectories(temporaryDirectory.resolve("Developer/usr/bin"));
        Path git = Files.createFile(tools.resolve("git"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        String empty = temporaryDirectory.resolve("no-such-folder").toString();

        assertTrue(Files.isExecutable(Path.of("/usr/bin/git")));
        assertEquals(Optional.empty(), SystemGitCommandRunner.findMacGit(Stream.of(empty, "/usr/bin", "/usr/bin/")));
        assertEquals(Optional.of(git),
                SystemGitCommandRunner.findMacGit(Stream.of(empty, "/usr/bin", tools.toString())));
    }

    @Test
    void outputPastTheLimitIsCutAndFlagged() throws Exception {
        GitCommand command = new GitCommand(fixture(List.of("output", "abc", "2000")), WORKING_FOLDER, Map.of(),
                GitCommand.Input.NONE, Optional.empty(), false, 1_024);

        GitCommandResult result = runner.run(command);

        assertTrue(result.successful());
        assertTrue(result.standardOutputTruncated());
        assertEquals(1_024, result.standardOutput().length());
    }

    @Test
    void whenGitFailsWhileItsOutputIsReadGitsOwnErrorIsReported() {
        GitCommand command = command(
                List.of("fail", "partial", "fatal: loose object 1234 is corrupt"), Optional.empty(), GitCommand.Input.NONE);

        GitStorageException failure = assertThrows(GitStorageException.class, () -> runner.stream(command, output -> {
            output.readAllBytes();
            throw new GitStorageException("Git returned incomplete object data");
        }));

        assertTrue(failure.getMessage().contains("loose object 1234 is corrupt"), failure.getMessage());
    }

    private String environment(String name, Map<String, String> environment) throws IOException, InterruptedException {
        GitCommand command = new GitCommand(fixture(List.of("environment", name)), WORKING_FOLDER, environment,
                GitCommand.Input.NONE, Optional.empty(), false, 1_024);
        GitCommandResult result = runner.run(command);
        assertTrue(result.successful());
        return result.standardOutput();
    }

    private GitCommand command(List<String> fixtureArguments, Optional<Duration> idleLimit, GitCommand.Input input) {
        return new GitCommand(fixture(fixtureArguments), WORKING_FOLDER, Map.of(), input, idleLimit, false, 4_096);
    }

    private GitCommand lfsUpload(List<String> fixtureArguments, Optional<Duration> idleLimit) {
        return new GitCommand(fixture(fixtureArguments), WORKING_FOLDER, Map.of(), GitCommand.Input.NONE, idleLimit,
                true, 4_096);
    }

    private static List<String> fixture(List<String> fixtureArguments) {
        String program = OS.WINDOWS.isCurrentOs() ? "java.exe" : "java";
        List<String> arguments = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", program).toString(),
                "-cp",
                System.getProperty("java.class.path"),
                NativeProcessFixture.class.getName()));
        arguments.addAll(fixtureArguments);
        return arguments;
    }

    private static void waitFor(Path file) throws Exception {
        for (int attempt = 0; attempt < 200 && (!Files.exists(file) || Files.size(file) == 0); attempt++) {
            Thread.sleep(25);
        }
    }

    private static void assertEventuallyDead(long pid) throws InterruptedException {
        for (int attempt = 0; attempt < 80 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false); attempt++) {
            Thread.sleep(25);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }
}
