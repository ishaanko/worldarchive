package dev.ishaanko.worldarchive.model;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.regex.Pattern;

/** The portable description of what a backup captured. */
public record BackupManifest(
        int formatVersion,
        BackupId backupId,
        WorldId worldId,
        String worldName,
        Optional<String> label,
        Instant createdAt,
        BackupTrigger trigger,
        long sourceFileCount,
        long sourceByteCount,
        long changedFileCount,
        String contentSha256,
        String inventorySha256,
        Optional<GameVersionStamp> gameVersion) {
    public static final int CURRENT_FORMAT_VERSION = 1;
    public static final int MAXIMUM_LABEL_LENGTH = 128;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public BackupManifest {
        if (formatVersion != CURRENT_FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported manifest format version: " + formatVersion);
        }
        SafeText.require(worldName, "worldName", 255);
        label.ifPresent(value -> SafeText.require(value, "label", MAXIMUM_LABEL_LENGTH));
        requireFourDigitYear(createdAt);
        requireCount(sourceFileCount, "sourceFileCount");
        requireCount(sourceByteCount, "sourceByteCount");
        requireCount(changedFileCount, "changedFileCount");
        requireSha256(contentSha256, "contentSha256");
        requireSha256(inventorySha256, "inventorySha256");
    }

    public static BackupManifest create(
            BackupId backupId,
            WorldId worldId,
            String worldName,
            Optional<String> label,
            Instant createdAt,
            BackupTrigger trigger,
            long sourceFileCount,
            long sourceByteCount,
            long changedFileCount,
            String contentSha256,
            String inventorySha256,
            Optional<GameVersionStamp> gameVersion) {
        return new BackupManifest(CURRENT_FORMAT_VERSION, backupId, worldId, worldName, label, createdAt, trigger,
                sourceFileCount, sourceByteCount, changedFileCount, contentSha256, inventorySha256, gameVersion);
    }

    // Every stored manifest writes the year with four digits, and a parsed Instant can be far outside that.
    private static void requireFourDigitYear(Instant createdAt) {
        int year;
        try {
            year = createdAt.atOffset(ZoneOffset.UTC).getYear();
        } catch (DateTimeException exception) {
            throw new IllegalArgumentException("createdAt is outside the portable date range", exception);
        }
        if (year < 0 || year > 9_999) {
            throw new IllegalArgumentException("createdAt must use a four-digit UTC year");
        }
    }

    private static void requireCount(long value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
    }

    private static void requireSha256(String value, String name) {
        if (!SHA256.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " must be 64 lowercase hexadecimal characters");
        }
    }
}
