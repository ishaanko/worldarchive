package dev.ishaanko.worldarchive.storage.git;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A failure with a known cause: tells a player what happened and the next step, and then what Git reported. */
final class GitRemoteFailure extends GitStorageException {
    // Only the host is taken from an address: the rest can hold a password, and a player types the line in a terminal.
    private static final Pattern SERVER = Pattern.compile("(https?://)(?:[^/@'\"\\s]*@)?([\\w.-]+(?::\\d+)?)");
    // The line asks and keeps the answer. "git ls-remote" would not ask when the repository is public. A Command
    // Prompt adds the space before "|" to the address; after the slash it is harmless.
    private static final String SIGN_IN = (System.getProperty("os.name").equals("Linux")
            ? "On Linux, Git first needs a credential helper. " : "")
            + "Choose Sync and use Git's sign-in window. If none opens, run \"echo url={server}/ | git credential fill"
            + " | git credential approve\" in a terminal (copy it from the README)";
    // What Git, Git LFS or the server prints in English. In another language, nothing matches and the text stays.
    private static final List<Known> KNOWN = List.of(
            new Known("^(batch response|LFS): (.*exceeded its LFS budget|.*quota exceeded"
                    + "|Insufficient server storage: |Bandwidth limit exceeded: )",
                    "The remote's storage or bandwidth for large files is used up. Free space or raise the"
                            + " limit there"),
            new Known("could not read (Username|Password) for .*terminal prompts disabled$"
                    + "|Git credentials for .* not found",
                    "Git could not sign in to {host} on its own. " + SIGN_IN, Next.SIGN_IN),
            new Known("^fatal: Authentication failed for ",
                    "{host} refused the user name, password or token that Git used. " + SIGN_IN,
                    Next.SIGN_IN),
            new Known("^fatal: repository '.*' not found$",
                    "{host} has no repository at this address, or the account that Git uses may not open it."
                            + " Check the Git remote's address and the account"),
            new Known("^fatal: unable to access .*requested URL returned error: 403$"
                    + "|^batch response: Authorization error: ",
                    "{host} did not allow this. Check that the account or token that Git uses may read the repository,"
                            + " and write to it for uploads"),
            new Known("^remote: error: File .* exceeds GitHub's file size limit of ",
                    "A file in this backup is over GitHub's limit for files outside Git LFS. Add its type to"
                            + " \"LFS patterns\" in the settings and make a new backup", Next.NEW_BACKUP),
            new Known("from HTTP 413$|requested URL returned error: 413$|Size must be less than or equal to \\d+$",
                    "The remote refused a file because it is too large for that server. Raise the upload limit there"
                            + " or use another server"),
            new Known("requested URL returned error: 429$|Rate limit exceeded: |^fatal: rate limited by ",
                    "The remote got too many requests and asks Git to wait. Wait a while"),
            new Known("^fatal: unable to access .*: (Could not resolve host: |Failed to connect to )|\": dial tcp",
                    "This computer could not reach {host}. Check the internet connection and the Git remote's"
                            + " address"));
    private final Known known;
    private final String reported;

    private GitRemoteFailure(Known known, String reported) {
        super(known.advice() + ". " + reported);
        this.known = known;
        this.reported = reported;
    }

    private enum Next { SYNC, SIGN_IN, NEW_BACKUP }

    private record Known(Pattern printed, String advice, Next next) {
        Known(String printed, String advice) {
            this(printed, advice, Next.SYNC);
        }

        Known(String printed, String advice, Next next) {
            this(Pattern.compile(printed), advice, next);
        }

        Known at(String scheme, String host) {
            String filled = advice.replace("{host}", host).replace("{server}", scheme + host);
            return new Known(printed, filled, next);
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
                    return new GitRemoteFailure(known.at(server.group(1), server.group(2)), reported);
                }
                if (!known.advice().contains("{host}")) {
                    return new GitRemoteFailure(known, reported);
                }
            }
        }
        return new GitStorageException(reported);
    }

    boolean needsSignIn() {
        return known.next() == Next.SIGN_IN;
    }

    /** The message of a backup that did not go up. */
    String afterUpload(String copyIsSafe) {
        return known.advice() + (known.next() == Next.NEW_BACKUP ? ". " : ", then choose Sync. ") + copyIsSafe + " " + reported;
    }
}
