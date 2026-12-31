package dev.ishaanko.worldarchive.storage.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.FolderOrigin;
import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The tool check reports Git and Git LFS separately and refuses a Git that is too old. */
final class GitToolProbeTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void aPartialOldOrUnreadableInstallationIsNeverReportedAvailable() throws Exception {
        GitToolHealth old = probe(versions("git version 2.20.1.windows.1"));
        GitToolHealth unparsed = probe(versions("git version test"));
        GitToolHealth lfsMissing = probe(withoutLfs("git version 2.53.0"));

        assertTrue(probe(versions("git version 2.53.0")).available());
        assertFalse(old.gitAvailable());
        assertTrue(old.gitFailure().orElseThrow().contains("found 2.20"));
        assertTrue(old.lfsAvailable());
        assertEquals("Git 2.29 or newer is required (found 2.20). Update Git, then restart the game."
                + " ZIP backups work without Git.", old.summary());
        assertEquals("Git 2.29 or newer is required (found 2.20). Update Git and install Git LFS, then restart the"
                + " game. ZIP backups work without Git.", probe(withoutLfs("git version 2.20.1")).summary());
        assertTrue(unparsed.gitFailure().orElseThrow().contains("git version test"));
        assertTrue(lfsMissing.gitAvailable());
        assertTrue(lfsMissing.lfsFailure().orElseThrow().contains("not a git command"));
    }

    @Test
    void aMacPlayerReadsHowToInstallWhatIsMissingOnAMac() {
        assertEquals("Git LFS is not installed, and Apple's Git comes without it. Install Homebrew from brew.sh, run"
                + " \"brew install git-lfs\" in the Terminal app, then restart the game. ZIP backups work without Git.",
                GitToolHealth.missing(true, true));
        assertEquals("Git and Git LFS are not installed. Install Homebrew from brew.sh, run \"brew install git git-lfs\""
                + " in the Terminal app, then restart the game. ZIP backups work without Git.",
                GitToolHealth.missing(false, true));
    }

    private static GitCommandRunner versions(String gitVersion) {
        return command -> new GitCommandResult(
                0, command.arguments().contains("lfs") ? "git-lfs/3.7.1" : gitVersion, "", false, false);
    }

    private static GitCommandRunner withoutLfs(String gitVersion) {
        return command -> command.arguments().contains("lfs")
                ? new GitCommandResult(1, "", "git: 'lfs' is not a git command", false, false)
                : new GitCommandResult(0, gitVersion, "", false, false);
    }

    private GitToolHealth probe(GitCommandRunner runner) throws InterruptedException {
        GitBackendSettings settings = new GitBackendSettings(
                true,
                temporaryDirectory.resolve("repository.git"),
                FolderOrigin.DEFAULT,
                "git",
                "origin",
                Optional.empty(),
                GitDestinationConfig.DEFAULT_LFS_PATTERNS,
                Duration.ofSeconds(5),
                1_024 * 1_024);
        return new GitToolProbe(settings, runner).probe();
    }
}
