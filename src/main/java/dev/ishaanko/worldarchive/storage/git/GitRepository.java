package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.support.AtomicFiles;
import dev.ishaanko.worldarchive.support.FileSystemSafety;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
import java.util.stream.Stream;

// Callers hold the repository lock for everything except reads.
final class GitRepository {
    private static final Pattern OBJECT_ID = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern PROGRESS = Pattern.compile(
            "(remote: )?(Enumerating objects|Counting objects|Compressing objects|Writing objects"
                    + "|Receiving objects|Resolving deltas|Delta compression|Total \\d"
                    + "|Uploading LFS objects|Downloading LFS objects).*");
    /** The variable that lets Git Credential Manager open its window. */
    static final String SIGN_IN_WINDOW = "GCM_INTERACTIVE";
    /** Enough to find a password or a phone, and a window that nobody sees does not hold up the backups for longer. */
    private static final Duration SIGN_IN_LIMIT = Duration.ofMinutes(5);
    private static final String MANAGED_CONFIG = "worldarchive/config";
    private final Path directory;
    private final GitBackendSettings settings;
    private final GitCommandRunner runner;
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

    boolean removedFromDefaultFolder() throws GitStorageException {
        requireDefaultFolderExists();
        return settings.folderOrigin() == FolderOrigin.DEFAULT
                && Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(directory.getParent());
    }

    /** For a delete, a missing default folder proves nothing: after lost settings, the backups are in another one. */
    void requireDefaultFolderExists() throws GitStorageException {
        Path folder = directory.getParent();
        if (settings.folderOrigin() == FolderOrigin.DEFAULT && Files.notExists(folder, LinkOption.NOFOLLOW_LINKS)) {
            throw new GitStorageException("The Git folder does not exist. Choose your old one in the settings, or make an"
                    + " empty one if you deleted the backups: " + folder);
        }
    }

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

    String network(String... arguments) throws IOException, InterruptedException, GitStorageException {
        return checked(networkResult(arguments));
    }

    GitCommandResult networkResult(String... arguments) throws IOException, InterruptedException {
        return networkResult(GitCommand.Input.NONE, false, arguments);
    }

    /** The only command that may open a window. Never "git credential fill", which prints the password. */
    GitCommandResult signIn(String... arguments) throws IOException, InterruptedException {
        return run(directory, Map.of(SIGN_IN_WINDOW, "Auto"), GitCommand.Input.NONE, Optional.of(SIGN_IN_LIMIT),
                inRepository(arguments));
    }

    // For every "git lfs push". A "git push" sends no LFS objects: only the pre-push hook would, and it is skipped.
    String uploadLfs(GitCommand.Input input, String... arguments)
            throws IOException, InterruptedException, GitStorageException {
        return checked(networkResult(input, true, arguments));
    }

    private GitCommandResult networkResult(GitCommand.Input input, boolean lfsUpload, String... arguments)
            throws IOException, InterruptedException {
        return runner.run(command(directory, Map.of("GIT_LFS_FORCE_PROGRESS", "1"), input,
                Optional.of(settings.commandTimeout()), lfsUpload, inRepository(arguments)));
    }

    void stream(GitCommand.Input input, GitCommandRunner.OutputReader reader, String... arguments)
            throws IOException, InterruptedException, GitStorageException {
        GitCommandResult result = runner.stream(
                command(directory, Map.of(), input, Optional.empty(), false, inRepository(arguments)), reader);
        if (!result.successful()) {
            throw GitRemoteFailure.of(result);
        }
    }

    Optional<String> resolve(String refName) throws IOException, InterruptedException, GitStorageException {
        GitCommandResult result = result("rev-parse", "--verify", "--quiet", "--end-of-options", refName + "^{commit}");
        if (result.exitCode() == 1) {
            return Optional.empty();
        }
        if (!result.successful()) {
            throw GitRemoteFailure.of(result);
        }
        return Optional.of(objectId(result.standardOutput()));
    }

    void updateRefs(List<String> instructions) throws IOException, InterruptedException, GitStorageException {
        if (!instructions.isEmpty()) {
            git(GitCommand.Input.utf8(String.join("\n", instructions) + "\n"), "update-ref", "--stdin");
        }
    }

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

    void deleteRef(String refName) throws IOException, GitStorageException {
        uninterruptibly(() -> result("update-ref", "-d", refName));
    }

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

    // Git LFS repeats the answer of the server for every request it made.
    static List<String> failureLines(GitCommandResult result) {
        String text = result.standardError().isBlank() ? result.standardOutput() : result.standardError();
        return text.lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty() && !PROGRESS.matcher(line).matches())
                .distinct()
                .toList();
    }

    static String failureMessage(GitCommandResult result) {
        String safe = SafeText.of(String.join(" ", failureLines(result)), "", 1_024);
        return safe.isEmpty()
                ? "Git command failed with exit code " + result.exitCode()
                : "Git command failed: " + safe;
    }

    private static GitStorageException unreachable(Path folder) {
        return new GitStorageException("The Git folder " + folder + " cannot be reached. Check that its drive is"
                + " connected, or choose another Git folder in the settings.");
    }

    // A link or a Windows junction is rejected; the folders above it may be links.
    static void requireOrdinaryFolder(Path folder, String problem) throws IOException, GitStorageException {
        BasicFileAttributes attributes =
                Files.readAttributes(folder, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!FileSystemSafety.isOrdinaryDirectory(attributes)) {
            throw new GitStorageException(problem);
        }
    }

    static void requireFreeSpace(Path folder, long needed, String purpose) throws IOException, GitStorageException {
        long usable = Files.getFileStore(folder).getUsableSpace();
        if (usable < needed) {
            throw new GitStorageException("There is not enough free space to " + purpose + " this backup: it needs "
                    + megabytes(needed) + " and " + megabytes(usable) + " is free. Free some space and try again.");
        }
    }

    private static String megabytes(long bytes) {
        return Math.max(1, (bytes + 999_999) / 1_000_000) + " MB";
    }

    private String[] inRepository(String... arguments) {
        return Stream.concat(Stream.of("--git-dir=" + directory), Stream.of(arguments)).toArray(String[]::new);
    }

    private GitCommand command(Path workingDirectory, Map<String, String> environment, GitCommand.Input input,
            Optional<Duration> idleLimit, boolean lfsUpload, String... arguments) {
        List<String> command = Stream.concat(Stream.of(settings.executable()), Stream.of(arguments)).toList();
        return new GitCommand(command, workingDirectory, environment, input, idleLimit, lfsUpload,
                settings.maximumOutputBytes());
    }

    private GitCommandResult run(Path workingDirectory, Map<String, String> environment, GitCommand.Input input,
            Optional<Duration> idleLimit, String... arguments) throws IOException, InterruptedException {
        return runner.run(command(workingDirectory, environment, input, idleLimit, false, arguments));
    }

    private String checked(GitCommandResult result) throws GitStorageException {
        if (!result.successful()) {
            throw GitRemoteFailure.of(result);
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

    // Unsets every attribute that could change stored bytes; this file outranks the global ones.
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

    // The age limit spares a Git command the player may be running by hand. An old lock that stays stops the work here:
    // a delete would otherwise change the remote and then fail on the lock. The other leftovers only take up space.
    private void removeLeftovers() throws IOException {
        Predicate<String> lock = name -> name.endsWith(".lock");
        for (Path file : staleFiles(directory, 1, lock)) {
            FileSystemSafety.deleteTree(file);
        }
        for (Path file : staleFiles(directory.resolve("refs"), Integer.MAX_VALUE, lock)) {
            FileSystemSafety.deleteTree(file);
        }
        staleFiles(directory, 1, name -> name.startsWith("fast_import_crash_")).forEach(GitTemporaryFiles::deleteTree);
        staleFiles(directory.resolve("objects").resolve("pack"), 1, name -> name.startsWith("tmp_"))
                .forEach(GitTemporaryFiles::deleteTree);
        Files.createDirectories(temporaryFolder());
        FileSystemSafety.deleteContents(temporaryFolder());
    }

    private List<Path> staleFiles(Path folder, int depth, Predicate<String> leftover) throws IOException {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        FileTime staleBefore = FileTime.from(Instant.now().minus(settings.commandTimeout()));
        try (Stream<Path> files = Files.find(folder, depth, (path, attributes) -> attributes.isRegularFile()
                && leftover.test(path.getFileName().toString())
                && attributes.lastModifiedTime().compareTo(staleBefore) < 0)) {
            return files.toList();
        }
    }
}
