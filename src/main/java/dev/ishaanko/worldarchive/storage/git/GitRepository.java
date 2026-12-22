package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.support.AtomicFiles;
import dev.ishaanko.worldarchive.support.FileSystemSafety;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * One bare repository and the Git commands run in it. {@link #prepare} readies it for a write. Its
 * settings live in {@code worldarchive/config}, which the repository configuration includes, so a user's
 * global configuration cannot install hooks, move LFS objects or change stored bytes. Callers hold the
 * repository lock for everything except reads.
 */
final class GitRepository {
    private static final Pattern OBJECT_ID = Pattern.compile("[0-9a-f]{40}");

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private static final Pattern PROGRESS = Pattern.compile(
            "(remote: )?(Enumerating objects|Counting objects|Compressing objects|Writing objects"
                    + "|Receiving objects|Resolving deltas|Delta compression|Total \\d"
                    + "|Uploading LFS objects|Downloading LFS objects).*");

    private static final String MANAGED_CONFIG = "worldarchive/config";

    private final Path directory;
    private final GitBackendSettings settings;
    private final GitCommandRunner runner;
    // Each is written to the repository's own configuration once per session.
    private boolean includeChecked;
    private boolean remoteConnected;

    GitRepository(GitBackendSettings settings, GitCommandRunner runner) {
        this.settings = settings;
        this.runner = runner;
        this.directory = settings.repository();
    }

    Path directory() {
        return directory;
    }

    GitBackendSettings settings() {
        return settings;
    }

    /** A temporary folder inside the repository, on the same volume as its objects. */
    Path temporaryFolder() {
        return directory.resolve("worldarchive").resolve("tmp");
    }

    boolean exists() throws GitStorageException, IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        requireOrdinaryFolder(directory, "WorldArchive does not use the Git repository " + directory
                + " because it is a link or not a folder. Move it away and try again.");
        return Files.isRegularFile(directory.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(directory.resolve("objects"), LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(directory.resolve("refs"), LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Whether this repository is gone without a trace from WorldArchive's default folder, which is
     * reachable or was never made. In a folder the player chose, it may sit on a drive that is away.
     */
    boolean removedFromDefaultFolder() {
        return settings.folderOrigin() == FolderOrigin.DEFAULT
                && Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)
                && FolderOrigin.DEFAULT.listable(directory.getParent());
    }

    /** Creates a missing default folder; a missing folder the player chose means its drive is away. */
    void requireFolder() throws IOException, GitStorageException {
        Path folder = directory.getParent();
        if (Files.isDirectory(folder)) {
            return;
        }
        if (settings.folderOrigin() == FolderOrigin.CHOSEN) {
            throw unreachable(folder);
        }
        try {
            Files.createDirectories(folder);
        } catch (FileAlreadyExistsException notAFolder) {
            throw unreachable(folder);
        }
    }

    void prepare() throws IOException, InterruptedException, GitStorageException {
        if (!exists()) {
            requireFolder();
            checked(run(directory.getParent(), Map.of(), GitCommand.Input.NONE, Optional.empty(),
                    "init", "--bare", "--quiet", "--object-format=sha1", directory.toString()));
            includeChecked = false;
            remoteConnected = false;
        }
        removeLeftovers();
        Files.createDirectories(directory.resolve("worldarchive").resolve("hooks"));
        writeIfChanged(directory.resolve(MANAGED_CONFIG), managedConfiguration());
        writeIfChanged(directory.resolve("info").resolve("attributes"), attributes());
        if (!includeChecked) {
            // Adds the include when no value matches, and keeps includes the player added.
            git("config", "--local", "--replace-all", "include.path", MANAGED_CONFIG, "^" + MANAGED_CONFIG + "$");
            includeChecked = true;
        }
    }

    void connectRemote() throws IOException, InterruptedException, GitStorageException {
        String url = settings.remoteUrl().orElseThrow(() -> new GitStorageException("This world has no Git remote"));
        if (!remoteConnected) {
            git("config", "--local", "--replace-all", "remote." + settings.remoteName() + ".url", url);
            remoteConnected = true;
        }
    }

    String git(String... arguments) throws IOException, InterruptedException, GitStorageException {
        return git(GitCommand.Input.NONE, arguments);
    }

    String git(GitCommand.Input input, String... arguments)
            throws IOException, InterruptedException, GitStorageException {
        return git(Map.of(), input, arguments);
    }

    String git(Map<String, String> environment, GitCommand.Input input, String... arguments)
            throws IOException, InterruptedException, GitStorageException {
        return checked(run(directory, environment, input, Optional.empty(), inRepository(arguments)));
    }

    GitCommandResult result(String... arguments) throws IOException, InterruptedException {
        return run(directory, Map.of(), GitCommand.Input.NONE, Optional.empty(), inRepository(arguments));
    }

    /** A network command may stay silent no longer than the idle limit. */
    String network(String... arguments) throws IOException, InterruptedException, GitStorageException {
        return checked(networkResult(arguments));
    }

    GitCommandResult networkResult(String... arguments) throws IOException, InterruptedException {
        return run(directory, Map.of("GIT_LFS_FORCE_PROGRESS", "1"), GitCommand.Input.NONE,
                Optional.of(settings.commandTimeout()), inRepository(arguments));
    }

    /** The reader consumes standard output while Git writes it. */
    void stream(GitCommand.Input input, GitCommandRunner.OutputReader reader, String... arguments)
            throws IOException, InterruptedException, GitStorageException {
        GitCommandResult result = runner.stream(
                command(directory, Map.of(), input, Optional.empty(), inRepository(arguments)), reader);
        if (!result.successful()) {
            throw new GitStorageException(failureMessage(result));
        }
    }

    Optional<String> resolve(String refName) throws IOException, InterruptedException, GitStorageException {
        GitCommandResult result = result("rev-parse", "--verify", "--quiet", "--end-of-options", refName + "^{commit}");
        if (result.exitCode() == 1) {
            return Optional.empty();
        }
        if (!result.successful()) {
            throw new GitStorageException(failureMessage(result));
        }
        return Optional.of(objectId(result.standardOutput()));
    }

    /** Applies ref changes such as {@code create <ref> <commit>} in one all-or-nothing transaction. */
    void updateRefs(List<String> instructions) throws IOException, InterruptedException, GitStorageException {
        if (!instructions.isEmpty()) {
            git(GitCommand.Input.utf8(String.join("\n", instructions) + "\n"), "update-ref", "--stdin");
        }
    }

    /** After an interrupted or failed transaction, what {@code refName} points at decides whether it applied. */
    void updateRefs(String refName, String commit, String... instructions)
            throws IOException, InterruptedException, GitStorageException {
        try {
            updateRefs(List.of(instructions));
        } catch (IOException | InterruptedException | GitStorageException failure) {
            if (!uninterruptibly(() -> resolve(refName)).equals(Optional.of(commit))) {
                throw failure;
            }
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Removes a private ref, also after a cancel; one that stays is dropped by the next compaction. */
    void deleteRef(String refName) throws IOException, GitStorageException {
        uninterruptibly(() -> result("update-ref", "-d", refName));
    }

    /** Runs work that must finish although the thread was interrupted; the flag is set again afterwards. */
    static <T> T uninterruptibly(GitInterruptibleOperation<T> work) throws IOException, GitStorageException {
        boolean interrupted = Thread.interrupted();
        try {
            return work.run();
        } catch (InterruptedException exception) {
            interrupted = true;
            throw new GitStorageException("The operation was cancelled while it was finishing", exception);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static String objectId(String value) throws GitStorageException {
        String objectId = value.trim();
        if (!isObjectId(objectId)) {
            throw new GitStorageException("Git returned an invalid object ID");
        }
        return objectId;
    }

    static boolean isObjectId(String value) {
        return OBJECT_ID.matcher(value).matches();
    }

    static boolean isSha256(String value) {
        return SHA256.matcher(value).matches();
    }

    /** Git's own explanation of a failure without progress lines, redacted and cut to a safe length. */
    static String failureMessage(GitCommandResult result) {
        String text = result.standardError().isBlank() ? result.standardOutput() : result.standardError();
        String detail = text.lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty() && !PROGRESS.matcher(line).matches())
                .collect(Collectors.joining(" "));
        String safe = SafeText.of(detail, "", 1_024);
        return safe.isEmpty()
                ? "Git command failed with exit code " + result.exitCode()
                : "Git command failed: " + safe;
    }

    private static GitStorageException unreachable(Path folder) {
        return new GitStorageException("The Git folder " + folder + " cannot be reached. Check that its drive is"
                + " connected, or choose another Git folder in the settings.");
    }

    /** Rejects a folder that is a link or a Windows junction; the folders above it may be links. */
    static void requireOrdinaryFolder(Path folder, String problem) throws IOException, GitStorageException {
        BasicFileAttributes attributes =
                Files.readAttributes(folder, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!FileSystemSafety.isOrdinaryDirectory(attributes)) {
            throw new GitStorageException(problem);
        }
    }

    private String[] inRepository(String... arguments) {
        return Stream.concat(Stream.of("--git-dir=" + directory), Stream.of(arguments)).toArray(String[]::new);
    }

    private GitCommand command(Path workingDirectory, Map<String, String> environment, GitCommand.Input input,
            Optional<Duration> idleLimit, String... arguments) {
        List<String> command = Stream.concat(Stream.of(settings.executable()), Stream.of(arguments)).toList();
        return new GitCommand(command, workingDirectory, environment, input, idleLimit, settings.maximumOutputBytes());
    }

    private GitCommandResult run(Path workingDirectory, Map<String, String> environment, GitCommand.Input input,
            Optional<Duration> idleLimit, String... arguments) throws IOException, InterruptedException {
        return runner.run(command(workingDirectory, environment, input, idleLimit, arguments));
    }

    private String checked(GitCommandResult result) throws GitStorageException {
        if (!result.successful()) {
            throw new GitStorageException(failureMessage(result));
        }
        if (result.standardOutputTruncated()) {
            throw new GitStorageException("Git printed more output than WorldArchive accepts");
        }
        return result.standardOutput();
    }

    // No hooks, no signed pushes (most hosts refuse them), and objects and refs reach the disk first.
    private String managedConfiguration() {
        Path hooks = directory.resolve("worldarchive").resolve("hooks");
        return """
                # Written by WorldArchive; changes are overwritten.
                [core]
                    autocrlf = false
                    filemode = false
                    logAllRefUpdates = false
                    longpaths = true
                    fsmonitor = false
                    hooksPath = %s
                    fsync = committed,reference
                    fsyncMethod = batch
                [gc]
                    auto = 0
                [maintenance]
                    auto = false
                [push]
                    gpgSign = false
                [lfs]
                    storage = lfs
                """.formatted(quoted(hooks.toString()));
    }

    // The first line unsets every attribute that could change stored bytes; this file outranks global ones.
    private String attributes() {
        StringBuilder attributes = new StringBuilder("# Written by WorldArchive; changes are overwritten.\n")
                .append("* -text -filter -ident -working-tree-encoding\n");
        for (String pattern : settings.lfsPatterns()) {
            attributes.append(pattern).append(" filter=lfs diff=lfs merge=lfs -text\n");
        }
        return attributes.toString();
    }

    private static String quoted(String value) {
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static void writeIfChanged(Path file, String content) throws IOException {
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && AtomicFiles.readUtf8(file).equals(content)) {
            return;
        }
        AtomicFiles.writeUtf8(file, content);
    }

    // Removes what a stopped Git left behind. No WorldArchive process uses these under the repository
    // lock; the age limit spares a Git command the player may be running by hand.
    private void removeLeftovers() throws IOException {
        Instant staleBefore = Instant.now().minus(settings.commandTimeout());
        deleteStale(directory, 1, staleBefore, name -> name.endsWith(".lock") || name.startsWith("fast_import_crash_"));
        deleteStale(directory.resolve("refs"), Integer.MAX_VALUE, staleBefore, name -> name.endsWith(".lock"));
        deleteStale(directory.resolve("objects").resolve("pack"), 1, staleBefore, name -> name.startsWith("tmp_"));
        GitTemporaryFiles.deleteContents(temporaryFolder());
    }

    private static void deleteStale(Path folder, int depth, Instant staleBefore, Predicate<String> leftover)
            throws IOException {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> files = Files.find(folder, depth, (path, attributes) -> attributes.isRegularFile()
                && leftover.test(path.getFileName().toString())
                && attributes.lastModifiedTime().compareTo(FileTime.from(staleBefore)) < 0)) {
            for (Path file : files.toList()) {
                try {
                    Files.deleteIfExists(file);
                } catch (NoSuchFileException ignored) {
                    // Git removed it itself.
                }
            }
        }
    }
}
