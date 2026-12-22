package dev.ishaanko.worldarchive.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupResult;
import dev.ishaanko.worldarchive.model.DestinationResult;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.support.Digests;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** What the Git end-to-end tests read and change behind the engine's back. */
final class GitCli {
    private GitCli() {
    }

    static String git(Path repository, String... arguments) throws Exception {
        return git(repository, new byte[0], Map.of(), arguments);
    }

    static String git(Path repository, byte[] input, Map<String, String> environment, String... arguments)
            throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "--git-dir", repository.toString()));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().putAll(environment);
        Process process = builder.start();
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(input);
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(true, process.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, process.exitValue(), String.join(" ", arguments) + ": " + output);
        return output;
    }

    static Path bareRepository(Path folder) throws Exception {
        git(Files.createDirectories(folder), "init", "--bare", "--quiet");
        return folder;
    }

    /** Each backup's branch commit on the remote, oldest first. */
    static Map<BackupId, String> remoteBranches(Path remote) throws Exception {
        Map<BackupId, String> branches = new LinkedHashMap<>();
        git(remote, "for-each-ref", "--sort=committerdate", "--format=%(objectname) %(refname)", "refs/heads/backups/")
                .lines()
                .filter(line -> !line.isBlank())
                .forEach(line -> branches.put(BackupId.parse(line.substring(line.length() - 36)),
                        line.substring(0, line.indexOf(' '))));
        return branches;
    }

    static String remoteBranch(Path remote, BackupId backupId) throws Exception {
        return git(remote, "for-each-ref", "--format=%(refname)", "refs/heads/backups/").lines()
                .filter(line -> line.endsWith(backupId.toString()))
                .findFirst()
                .orElseThrow();
    }

    static String remoteMain(Path remote) throws Exception {
        return git(remote, "rev-parse", "refs/heads/main").strip();
    }

    static Path lfsObject(Path repository, byte[] contents) {
        String sha256 = Digests.hex(Digests.sha256().digest(contents));
        return repository.resolve("lfs").resolve("objects")
                .resolve(sha256.substring(0, 2)).resolve(sha256.substring(2, 4)).resolve(sha256);
    }

    static DestinationResult gitCopy(BackupResult result) {
        return result.destinations().stream()
                .filter(destination -> destination.destination() == DestinationType.GIT)
                .findFirst()
                .orElseThrow();
    }

    /** Only Git, with the world's remote. */
    static WorldArchiveConfig remoteConfig(TestWorld world, Path remote, RemoteUpload upload) {
        WorldArchiveConfig gitOnly = Engine.onlyDestination(DestinationType.GIT,
                Engine.world(world.id(), world.path(), Optional.of(remote.toString()), StoragePolicy.defaults()));
        GitDestinationConfig git = gitOnly.git();
        return gitOnly.withGit(new GitDestinationConfig(
                git.enabled(), git.repository(), git.remoteName(), git.triggers(), git.lfsPatterns(), upload));
    }

    static long fileCount(Path folder) throws IOException {
        try (var files = Files.walk(folder)) {
            return files.filter(Files::isRegularFile).count();
        }
    }
}
