package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.config.RemoteUrlPolicy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * @param repository the folder that holds one bare repository per world, or one repository itself
 * @param remoteUrl the remote of one repository; a store's own settings have none
 * @param commandTimeout how long a network command or tool check may print nothing before it is stopped
 * @param clock its zone decides the local day for {@link RemoteUpload#ONCE_A_DAY}
 */
public record GitBackendSettings(
        boolean enabled,
        Path repository,
        FolderOrigin folderOrigin,
        String executable,
        String remoteName,
        Optional<String> remoteUrl,
        List<String> lfsPatterns,
        Duration commandTimeout,
        int maximumOutputBytes,
        RemoteUpload remoteUpload,
        Clock clock) {
    public static final List<String> DEFAULT_LFS_PATTERNS = GitDestinationConfig.DEFAULT_LFS_PATTERNS;

    public static final Duration DEFAULT_COMMAND_TIMEOUT = Duration.ofMinutes(5);

    public static final int DEFAULT_MAXIMUM_OUTPUT_BYTES = 8 * 1_024 * 1_024;

    public GitBackendSettings {
        repository = repository.toAbsolutePath().normalize();
        remoteUrl = remoteUrl.map(RemoteUrlPolicy::validatePlain);
        lfsPatterns = List.copyOf(lfsPatterns);
    }

    public GitBackendSettings(
            boolean enabled,
            Path repository,
            FolderOrigin folderOrigin,
            String executable,
            String remoteName,
            Optional<String> remoteUrl,
            List<String> lfsPatterns,
            Duration commandTimeout,
            int maximumOutputBytes) {
        this(enabled, repository, folderOrigin, executable, remoteName, remoteUrl, lfsPatterns, commandTimeout,
                maximumOutputBytes, RemoteUpload.EVERY_BACKUP, Clock.systemDefaultZone());
    }

    /** The configuration's Git folder must be filled in. */
    public static GitBackendSettings from(GitDestinationConfig config, FolderOrigin folderOrigin, Clock clock) {
        return new GitBackendSettings(
                config.enabled(),
                config.repository().orElseThrow(() -> new IllegalArgumentException("The Git folder is not set")),
                folderOrigin,
                "git",
                config.remoteName(),
                Optional.empty(),
                config.lfsPatterns(),
                DEFAULT_COMMAND_TIMEOUT,
                DEFAULT_MAXIMUM_OUTPUT_BYTES,
                config.remoteUpload(),
                clock);
    }

    GitBackendSettings withRepository(Path singleRepository, Optional<String> singleRemoteUrl) {
        return new GitBackendSettings(
                enabled,
                singleRepository,
                folderOrigin,
                executable,
                remoteName,
                singleRemoteUrl,
                lfsPatterns,
                commandTimeout,
                maximumOutputBytes,
                remoteUpload,
                clock);
    }
}
