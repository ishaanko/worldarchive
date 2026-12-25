package dev.ishaanko.worldarchive.storage.git;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A failure with a known cause: tells a player what happened and the next step, and then what Git reported. */
final class GitRemoteFailure extends GitStorageException {
    // Only the host is taken from an address: the rest can hold a password, and a player types the line in a terminal.
    private static final Pattern SERVER = Pattern.compile("(https?://)(?:[^/@'\"\\s]*@)?([\\w.-]+(?::\\d+)?)");
    // Git for Windows opens its sign-in window for this and keeps the answer. "git ls-remote" would not ask when the
    // repository is public. A Command Prompt adds the space before "|" to the address; after the slash it is harmless.
    private static final String SIGN_IN =
            "Run \"echo url={server}/ | git credential fill | git credential approve\" in a terminal and sign in";
    // What Git, Git LFS or the server prints in English. In another language, nothing matches and the text stays.
    private static final List<Known> KNOWN = List.of(
            new Known("^(batch response|LFS): (.*exceeded its LFS budget|.*quota exceeded"
                    + "|Insufficient server storage: |Bandwidth limit exceeded: )",
                    "The remote's storage or bandwidth for large files is used up. Free space or raise the limit there"),
            new Known("could not read (Username|Password) for .*terminal prompts disabled$"
                    + "|Git credentials for .* not found",
                    "Git on this computer is not signed in to {host}. " + SIGN_IN),
            new Known("^fatal: Authentication failed for ",
                    "{host} refused the user name, password or token that Git used. " + SIGN_IN + " again"),
            new Known("^fatal: repository '.*' not found$",
                    "{host} has no repository at this address, or the account that Git uses may not open it."
                            + " Check the Git remote's address and the account"),
            new Known("from HTTP 413$|requested URL returned error: 413$|Size must be less than or equal to \\d+$",
                    "The remote refused a file because it is too large for that server. Raise the upload limit there"
                            + " or use another server"),
            new Known("requested URL returned error: 429$|Rate limit exceeded: ",
                    "The remote got too many requests and asks Git to wait. Wait a while"),
            new Known("^fatal: unable to access .*: (Could not resolve host: |Failed to connect to )|\": dial tcp",
                    "This computer could not reach {host}. Check the internet connection and the Git remote's address"));
    private final String advice;
    private final String reported;

    private GitRemoteFailure(String advice, String reported) {
        super(advice + ". " + reported);
        this.advice = advice;
        this.reported = reported;
    }

    private record Known(Pattern printed, String advice) {
        Known(String printed, String advice) {
            this(Pattern.compile(printed), advice);
        }
    }

    /** The failure of this command; one with an unknown cause has only the text of Git. */
    static GitStorageException of(GitCommandResult result) {
        String reported = GitRepository.failureMessage(result);
        List<String> lines = GitRepository.failureLines(result);
        for (Known known : KNOWN) {
            for (String line : lines) {
                if (!known.printed().matcher(line).find()) {
                    continue;
                }
                Matcher server = SERVER.matcher(line);
                if (server.find()) {
                    return new GitRemoteFailure(known.advice().replace("{host}", server.group(2))
                            .replace("{server}", server.group(1) + server.group(2)), reported);
                }
                if (!known.advice().contains("{host}")) {
                    return new GitRemoteFailure(known.advice(), reported);
                }
            }
        }
        return new GitStorageException(reported);
    }

    /** The message of a backup that did not go up. */
    String afterUpload(String copyIsSafe) {
        return advice + ", then choose Sync. " + copyIsSafe + " " + reported;
    }
}
