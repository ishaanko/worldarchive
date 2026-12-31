package dev.ishaanko.worldarchive.storage.git;

import java.util.Optional;

/** {@code gitRuns} is also true for a Git that is too old to be available. */
public record GitToolHealth(
        boolean gitRuns,
        Optional<String> gitVersion,
        Optional<String> lfsVersion,
        Optional<String> gitFailure,
        Optional<String> lfsFailure) {
    public boolean gitAvailable() {
        return gitVersion.isPresent();
    }

    public boolean lfsAvailable() {
        return lfsVersion.isPresent();
    }

    public boolean available() {
        return gitAvailable() && lfsAvailable();
    }

    public String summary() {
        if (available()) {
            return "Git and Git LFS are available";
        }
        if (gitRuns && !gitAvailable()) {
            return gitFailure.orElseThrow() + ". Update Git" + (lfsAvailable() ? "" : " and install Git LFS")
                    + ", then restart the game. ZIP backups work without Git.";
        }
        return missing(gitRuns, SystemGitCommandRunner.isMac());
    }

    static String missing(boolean hasGit, boolean mac) {
        String problem = hasGit ? "Git LFS is not installed" : "Git and Git LFS are not installed";
        String install = hasGit ? "Install Git LFS" : "Install Git with Git LFS";
        if (mac) {
            problem += hasGit ? ", and Apple's Git comes without it" : "";
            install = "Install Homebrew from brew.sh, run \"brew install " + (hasGit ? "" : "git ")
                    + "git-lfs\" in the Terminal app";
        }
        return problem + ". " + install + ", then restart the game. ZIP backups work without Git.";
    }
}
