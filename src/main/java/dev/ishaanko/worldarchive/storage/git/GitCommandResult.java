package dev.ishaanko.worldarchive.storage.git;

public record GitCommandResult(
        int exitCode,
        String standardOutput,
        String standardError,
        boolean standardOutputTruncated,
        boolean standardErrorTruncated) {
    public boolean successful() {
        return exitCode == 0;
    }
}
