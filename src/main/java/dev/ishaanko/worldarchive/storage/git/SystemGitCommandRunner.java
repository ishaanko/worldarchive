package dev.ishaanko.worldarchive.storage.git;

import java.io.File;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// Output goes to files: a helper holding a handle (SSH control master) never holds a command back.
public final class SystemGitCommandRunner implements GitCommandRunner {
    private static final long TERMINATION_GRACE_MILLIS = 500;
    private static final long TREE_READ_MILLIS = 20;
    private static final int TREE_READS = 20;
    private static final long STOP_LIMIT_MILLIS = 500;
    private static final long IDLE_CHECK_MILLIS = 250;
    private static final long FAILED_EXIT_WAIT_MILLIS = 100;
    private static final Pattern CREDENTIAL_MANAGER =
            Pattern.compile("git-credential-manager.*|.+\\.UI(\\.exe)?", Pattern.CASE_INSENSITIVE);
    private static final Set<String> COMMAND_VARIABLES = Set.of("GIT_AUTHOR_DATE", "GIT_AUTHOR_EMAIL",
            "GIT_AUTHOR_NAME", "GIT_COMMITTER_DATE", "GIT_COMMITTER_EMAIL", "GIT_COMMITTER_NAME",
            "GIT_LFS_FORCE_PROGRESS", GitRepository.SIGN_IN_WINDOW);
    // A macOS game started from the Dock has a minimal PATH without the folders of Homebrew, Git LFS and MacPorts.
    private static final List<String> MAC_TOOL_FOLDERS =
            isMac() ? List.of("/opt/homebrew/bin", "/usr/local/bin", "/opt/local/bin") : List.of();
    private static final Path MAC_STUB_FOLDER = Path.of("/usr/bin");
    private volatile boolean signInsEnded;
    private volatile String macGit;

    /** For a quit: closes an open sign-in window, and no other opens. Every other command goes on. */
    public void endSignIns() {
        signInsEnded = true;
    }

    @Override
    public GitCommandResult run(GitCommand command) throws IOException, InterruptedException {
        if (!command.lfsUpload()) {
            return run(command, Map.of(), written -> !written.isEmpty());
        }
        TransferProgress progress = new TransferProgress(command.idleTimeout().orElse(Duration.ZERO));
        try (OutputFile transfers = OutputFile.create()) {
            // Only for uploads: Git LFS flushes this file to disk after every line, which makes a download much slower.
            return run(command, Map.of("GIT_LFS_PROGRESS", transfers.path().toAbsolutePath().toString()),
                    written -> progress.advanced(written, transfers.readNew(), System.nanoTime()));
        }
    }

    private GitCommandResult run(GitCommand command, Map<String, String> variables, Predicate<String> advanced)
            throws IOException, InterruptedException {
        try (OutputFile output = OutputFile.create(); OutputFile error = OutputFile.create()) {
            ProcessBuilder builder = builder(command)
                    .redirectOutput(output.path().toFile())
                    .redirectError(error.path().toFile());
            builder.environment().putAll(variables);
            int exitCode = execute(builder, command, () -> advanced.test(output.readNew() + error.readNew()), _ -> {
            });
            int limit = command.maximumOutputBytes();
            return new GitCommandResult(
                    exitCode, output.read(limit), error.read(limit), output.size() > limit, error.size() > limit);
        }
    }

    @Override
    public GitCommandResult stream(GitCommand command, OutputReader reader)
            throws IOException, InterruptedException, GitStorageException {
        int limit = command.maximumOutputBytes();
        try (OutputFile error = OutputFile.create()) {
            ProcessBuilder builder = builder(command).redirectError(error.path().toFile());
            int exitCode = execute(builder, command, () -> !error.readNew().isEmpty(), process -> {
                InputStream output = process.getInputStream();
                try (CancelWatch _ = new CancelWatch(process)) {
                    reader.read(output);
                } catch (IOException | GitStorageException exception) {
                    if (Thread.interrupted()) {
                        InterruptedException cancelled = new InterruptedException("The Git command was cancelled");
                        cancelled.addSuppressed(exception);
                        throw cancelled;
                    }
                    if (!process.waitFor(FAILED_EXIT_WAIT_MILLIS, TimeUnit.MILLISECONDS) || process.exitValue() == 0) {
                        throw exception;
                    }
                    GitStorageException failure = new GitStorageException(GitRepository.failureMessage(
                            new GitCommandResult(process.exitValue(), "", error.read(limit), false, false)));
                    failure.addSuppressed(exception);
                    throw failure;
                } finally {
                    // Not before the catch: a closed pipe ends Git, whose exit would then replace the reader's error.
                    output.close();
                }
            });
            return new GitCommandResult(exitCode, "", error.read(limit), false, error.size() > limit);
        }
    }

    private interface ProcessBody<E extends Exception> {
        void accept(Process process) throws IOException, InterruptedException, E;
    }

    private <E extends Exception> int execute(ProcessBuilder builder, GitCommand command,
            BooleanSupplier advanced, ProcessBody<E> body) throws IOException, InterruptedException, E {
        requireAllowed(command);
        Process process;
        try {
            process = builder.start();
        } catch (IOException exception) {
            throw new IOException("Git could not be started. Install Git and make sure it is on PATH.", exception);
        }
        boolean exited = false;
        try {
            InputFeed input = InputFeed.start(process, command.standardInput());
            body.accept(process);
            if (Thread.interrupted()) {
                throw new InterruptedException("The Git command was cancelled");
            }
            awaitExit(process, command, advanced);
            exited = true;
            input.finish(process.exitValue());
            return process.exitValue();
        } finally {
            if (!exited) {
                terminate(process);
            }
        }
    }

    private ProcessBuilder builder(GitCommand command) throws IOException, InterruptedException {
        List<String> arguments = new ArrayList<>(command.arguments());
        arguments.set(0, program(arguments.getFirst()));
        ProcessBuilder builder = new ProcessBuilder(arguments).directory(command.workingDirectory().toFile());
        Map<String, String> environment = builder.environment();
        environment.keySet().removeIf(name -> name.toUpperCase(Locale.ROOT).startsWith("GIT_"));
        environment.remove("SSH_ASKPASS_REQUIRE");
        environment.put("GIT_TERMINAL_PROMPT", "0");
        environment.put("GCM_INTERACTIVE", "Never");
        environment.put("GIT_ASKPASS", "");
        environment.put("SSH_ASKPASS", "");
        command.environment().forEach((name, value) -> {
            if (!COMMAND_VARIABLES.contains(name)) {
                throw new IllegalArgumentException("Git command sets an unsupported variable: " + name);
            }
            environment.put(name, value);
        });
        if (!MAC_TOOL_FOLDERS.isEmpty()) {
            Set<String> path = pathFolders().collect(Collectors.toCollection(LinkedHashSet::new));
            path.addAll(MAC_TOOL_FOLDERS);
            environment.put("PATH", String.join(File.pathSeparator, path));
        }
        return builder;
    }

    private String program(String executable) throws IOException, InterruptedException {
        if (!isMac() || !executable.equals("git")) {
            return executable;
        }
        if (macGit == null) {
            Stream<String> folders = Stream.of(MAC_TOOL_FOLDERS.stream(), pathFolders(), appleToolFolder())
                    .flatMap(found -> found);
            macGit = findMacGit(folders)
                    .orElseThrow(() -> new IOException(GitToolHealth.missing(false, true)))
                    .toString();
        }
        return macGit;
    }

    /** Never the one in /usr/bin: without Apple's developer tools, that stub opens a dialog to install them. */
    static Optional<Path> findMacGit(Stream<String> folders) {
        return folders.map(Path::of)
                .filter(folder -> !folder.equals(MAC_STUB_FOLDER))
                .map(folder -> folder.resolve("git"))
                .filter(Files::isExecutable)
                .findFirst();
    }

    // The folder of the Git that the stub would run. This command opens no dialog; without the tools it only fails.
    private static Stream<String> appleToolFolder() throws IOException, InterruptedException {
        Process process = new ProcessBuilder("/usr/bin/xcode-select", "-p")
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        String developerFolder = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        return process.waitFor() == 0 ? Stream.of(developerFolder + "/usr/bin") : Stream.empty();
    }

    private static Stream<String> pathFolders() {
        return Stream.of(System.getenv().getOrDefault("PATH", "").split(File.pathSeparator))
                .filter(entry -> !entry.isBlank());
    }

    static boolean isMac() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("mac") || os.contains("darwin");
    }

    private void requireAllowed(GitCommand command) throws IOException {
        if (signInsEnded && command.environment().containsKey(GitRepository.SIGN_IN_WINDOW)) {
            throw new IOException("The game closed during the sign-in");
        }
    }

    private void awaitExit(Process process, GitCommand command, BooleanSupplier advanced)
            throws IOException, InterruptedException {
        Optional<Duration> idleLimit = command.idleTimeout();
        if (idleLimit.isEmpty()) {
            process.waitFor();
            return;
        }
        long limit = idleLimit.get().toNanos();
        long lastChange = System.nanoTime();
        while (!process.waitFor(IDLE_CHECK_MILLIS, TimeUnit.MILLISECONDS)) {
            requireAllowed(command);
            if (advanced.getAsBoolean()) {
                lastChange = System.nanoTime();
            } else if (System.nanoTime() - lastChange >= limit) {
                throw new GitCommandTimeoutException(idleLimit.get());
            }
        }
    }

    // The tree is read while the root still runs, because Git for Windows' launcher and a transport helper
    // outlive a killed parent. Children are asked first, so Git can remove its lock files.
    private static void terminate(Process process) {
        boolean interrupted = Thread.interrupted();
        List<ProcessHandle> tree = new ArrayList<>(List.of(process.toHandle()));
        List<ProcessHandle> managers = new ArrayList<>();
        try {
            holdTree(process, tree);
            tree.sort(Comparator.comparingInt((ProcessHandle handle) -> depth(handle, process.pid())).reversed());
            managers.addAll(tree.stream().filter(SystemGitCommandRunner::isCredentialManager).toList());
            tree.forEach(ProcessHandle::destroy);
            signal("CONT", tree);
        } catch (InterruptedException exception) {
            interrupted = true;
        }
        List<ProcessHandle> running = new ArrayList<>(tree);
        long lastEnd = System.nanoTime();
        while (!interrupted && !running.isEmpty()
                && System.nanoTime() - lastEnd < TimeUnit.MILLISECONDS.toNanos(TERMINATION_GRACE_MILLIS)) {
            List<ProcessHandle> ended = running.stream().filter(handle -> !handle.isAlive()).toList();
            if (!ended.isEmpty()) {
                running.removeAll(ended);
                running.addAll(destroyLateChildren(ended, managers, tree));
                lastEnd = System.nanoTime();
                continue;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException exception) {
                interrupted = true;
            }
        }
        running.forEach(ProcessHandle::destroyForcibly);
        // Only now: this closes the pipes, which waits for a process that is stopped or does not read its input.
        process.destroyForcibly();
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * A process can start another one after the tree was read, which would then outlive the cancel. A stopped process
     * cannot, so each is stopped before its children are read. On a busy computer that takes a while, and a process
     * that is just starting another one finishes that first. Windows cannot stop one, and has destroyLateChildren.
     */
    private static void holdTree(Process process, List<ProcessHandle> tree) throws InterruptedException {
        List<ProcessHandle> added = List.copyOf(tree);
        for (int reads = 0; reads < TREE_READS && !added.isEmpty(); reads++) {
            signal("STOP", added);
            long stopSent = System.nanoTime();
            do {
                Thread.sleep(TREE_READ_MILLIS);
            } while (anyRuns(added) && System.nanoTime() - stopSent < TimeUnit.MILLISECONDS.toNanos(STOP_LIMIT_MILLIS));
            added = process.descendants()
                    .filter(handle -> !tree.contains(handle) && !isBrowser(handle, process.pid()))
                    .toList();
            tree.addAll(added);
        }
    }

    private static boolean anyRuns(List<ProcessHandle> processes) throws InterruptedException {
        if (File.separatorChar == '\\') {
            return false;
        }
        String ids = processes.stream().map(handle -> Long.toString(handle.pid())).collect(Collectors.joining(","));
        try {
            Process states = new ProcessBuilder("ps", "-o", "stat=", "-p", ids)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            String output = new String(states.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            states.waitFor();
            // T is stopped, and Z has ended.
            return output.lines().map(String::strip).anyMatch(state -> !state.startsWith("T") && !state.startsWith("Z"));
        } catch (IOException _) {
            // Without the ps program, the pause before this has to be enough.
            return false;
        }
    }

    // Windows still names the parent of a process when that parent is dead, and only a dead one starts no more.
    // Elsewhere this finds nothing.
    private static List<ProcessHandle> destroyLateChildren(List<ProcessHandle> ended, List<ProcessHandle> managers,
            List<ProcessHandle> tree) {
        List<ProcessHandle> late = ended.stream()
                .filter(handle -> !managers.contains(handle))
                .flatMap(ProcessHandle::children)
                .filter(child -> !tree.contains(child))
                .toList();
        tree.addAll(late);
        managers.addAll(late.stream().filter(SystemGitCommandRunner::isCredentialManager).toList());
        late.forEach(ProcessHandle::destroy);
        return late;
    }

    private static void signal(String name, List<ProcessHandle> processes) throws InterruptedException {
        if (File.separatorChar == '\\') {
            return;
        }
        List<String> command = new ArrayList<>(List.of("kill", "-" + name));
        processes.forEach(handle -> command.add(Long.toString(handle.pid())));
        try {
            new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                    .waitFor();
        } catch (IOException _) {
            // Without the kill program, the tree is only as complete as on Windows.
        }
    }

    // Git Credential Manager can be the parent of the player's web browser, which must stay open.
    private static boolean isBrowser(ProcessHandle handle, long rootPid) {
        return !isCredentialManager(handle)
                && Stream.iterate(handle.parent(), Optional::isPresent, parent -> parent.get().parent())
                        .takeWhile(parent -> parent.get().pid() != rootPid)
                        .limit(64)
                        .anyMatch(parent -> isCredentialManager(parent.get()));
    }

    // It can run below a launcher of the same name, and before 2.1 its windows were programs of their own.
    private static boolean isCredentialManager(ProcessHandle handle) {
        return handle.info().command()
                .filter(command -> CREDENTIAL_MANAGER.matcher(Path.of(command).getFileName().toString()).matches())
                .isPresent();
    }

    private static int depth(ProcessHandle handle, long rootPid) {
        int depth = 0;
        Optional<ProcessHandle> current = Optional.of(handle);
        while (current.isPresent() && current.get().pid() != rootPid && depth < 64) {
            depth++;
            current = current.get().parent();
        }
        return depth;
    }

    private static final class CancelWatch implements AutoCloseable {
        private final AtomicBoolean done = new AtomicBoolean();
        private final Thread watcher;

        CancelWatch(Process process) {
            Thread caller = Thread.currentThread();
            watcher = Thread.ofVirtual().name("worldarchive-git-cancel").start(() -> {
                while (!done.get() && process.isAlive()) {
                    if (caller.isInterrupted()) {
                        terminate(process);
                        return;
                    }
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
                }
            });
        }

        @Override
        public void close() {
            done.set(true);
            LockSupport.unpark(watcher);
            boolean interrupted = Thread.interrupted();
            while (watcher.isAlive()) {
                try {
                    watcher.join();
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class OutputFile implements AutoCloseable {
        private final Path path;
        private long position;

        private OutputFile(Path path) {
            this.path = path;
        }

        static OutputFile create() throws IOException {
            return new OutputFile(Files.createTempFile("worldarchive-git-", ".log"));
        }

        Path path() {
            return path;
        }

        String readNew() {
            try (InputStream input = Files.newInputStream(path)) {
                input.skipNBytes(position);
                byte[] bytes = input.readAllBytes();
                position += bytes.length;
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (IOException exception) {
                return "";
            }
        }

        long size() {
            try {
                return Files.size(path);
            } catch (IOException exception) {
                return 0;
            }
        }

        String read(int maximumBytes) throws IOException {
            try (InputStream input = Files.newInputStream(path)) {
                return new String(input.readNBytes(maximumBytes), StandardCharsets.UTF_8);
            }
        }

        @Override
        public void close() {
            try {
                Files.deleteIfExists(path);
            } catch (IOException _) {
                // A descendant on Windows may still hold the file; it is small and in temp.
            }
        }
    }

    private static final class InputFeed extends FilterOutputStream {
        private Thread writer;
        private volatile boolean broken;
        private volatile IOException failure;

        private InputFeed(OutputStream pipe) {
            super(pipe);
        }

        static InputFeed start(Process process, GitCommand.Input input) {
            InputFeed feed = new InputFeed(process.getOutputStream());
            feed.writer = Thread.ofVirtual().name("worldarchive-git-input").start(() -> {
                try (feed) {
                    input.writeTo(feed);
                } catch (IOException exception) {
                    feed.failure = exception;
                }
            });
            return feed;
        }

        void finish(int exitCode) throws IOException, InterruptedException {
            writer.join();
            if (failure == null || broken && exitCode != 0) {
                return;
            }
            throw broken ? new IOException("Git stopped reading its input before it finished", failure) : failure;
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            try {
                out.write(bytes, offset, length);
            } catch (IOException exception) {
                broken = true;
                throw exception;
            }
        }

        @Override
        public void write(int value) throws IOException {
            write(new byte[] {(byte) value}, 0, 1);
        }

        @Override
        public void close() throws IOException {
            try {
                out.close();
            } catch (IOException exception) {
                broken = true;
                throw exception;
            }
        }
    }
}
