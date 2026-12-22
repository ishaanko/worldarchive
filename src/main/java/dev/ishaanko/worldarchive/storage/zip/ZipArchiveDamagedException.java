package dev.ishaanko.worldarchive.storage.zip;

/** The bytes are not a whole WorldArchive backup, so trying again cannot help; other I/O failures may pass. */
public final class ZipArchiveDamagedException extends ZipBackupException {
    public ZipArchiveDamagedException(String message) {
        super(message);
    }

    public ZipArchiveDamagedException(String message, Throwable cause) {
        super(message, cause);
    }
}
