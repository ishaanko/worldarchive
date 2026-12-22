package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.SafeText;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Checks Git and Git LFS independently, so a partial installation is never reported healthy. */
public final class GitToolProbe {
    private static final Pattern GIT_VERSION = Pattern.compile("git version (\\d{1,6})\\.(\\d{1,6})\\b");

    private final GitBackendSettings settings;
    private final GitCommandRunner runner;

    public GitToolProbe(GitBackendSettings settings, GitCommandRunner runner) {
        this.settings = settings;
        this.runner = runner;
    }

    public GitToolHealth probe() throws InterruptedException {
        Result git = requireSupportedVersion(run("--version"));
        Result lfs = run("lfs", "version");
        return new GitToolHealth(git.version(), lfs.version(), git.failure(), lfs.failure());
    }

    private Result run(String... arguments) throws InterruptedException {
        Path workingDirectory = settings.repository().getParent();
        if (workingDirectory == null || !Files.isDirectory(workingDirectory)) {
            workingDirectory = Path.of("").toAbsolutePath();
        }
        List<String> command = Stream.concat(Stream.of(settings.executable()), Stream.of(arguments)).toList();
        try {
            GitCommandResult result = runner.run(new GitCommand(command, workingDirectory, Map.of(),
                    GitCommand.Input.NONE, Optional.of(settings.commandTimeout()), settings.maximumOutputBytes()));
            String output = result.standardOutput().isBlank() ? result.standardError() : result.standardOutput();
            String text = SafeText.of(output, result.successful() ? "version reported" : "the check failed", 512);
            return result.successful() ? Result.available(text) : Result.failed(text);
        } catch (IOException exception) {
            return Result.failed(SafeText.from(exception, "the tool could not be started", 512));
        }
    }

    // Git 2.29 is the oldest with every option used here (--no-write-fetch-head, --object-format).
    private static Result requireSupportedVersion(Result git) {
        if (git.version().isEmpty()) {
            return git;
        }
        Matcher matcher = GIT_VERSION.matcher(git.version().get());
        if (!matcher.find()) {
            return Result.failed("Git version could not be read from: " + git.version().get());
        }
        int major = Integer.parseInt(matcher.group(1));
        int minor = Integer.parseInt(matcher.group(2));
        if (major > 2 || major == 2 && minor >= 29) {
            return git;
        }
        return Result.failed("Git 2.29 or newer is required (found " + major + "." + minor + ")");
    }

    private record Result(Optional<String> version, Optional<String> failure) {
        static Result available(String version) {
            return new Result(Optional.of(version), Optional.empty());
        }

        static Result failed(String failure) {
            return new Result(Optional.empty(), Optional.of(failure));
        }
    }
}
