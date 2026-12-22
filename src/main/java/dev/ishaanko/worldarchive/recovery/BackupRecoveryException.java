package dev.ishaanko.worldarchive.recovery;

public final class BackupRecoveryException extends RuntimeException {
    public BackupRecoveryException(String message) {
        super(message);
    }

    public BackupRecoveryException(String message, Throwable cause) {
        super(message, cause);
    }
}
