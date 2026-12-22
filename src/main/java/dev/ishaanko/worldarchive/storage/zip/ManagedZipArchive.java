package dev.ishaanko.worldarchive.storage.zip;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.SensitiveDataRedactor;
import dev.ishaanko.worldarchive.model.WorldId;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 0.1.0 named archives {@code <timestamp>_<backup id>.zip}; the backup ID is the identity in both forms. */
record ManagedZipArchive(WorldId worldId, BackupId backupId, Path archive) {
    static final String CHECKSUM_SUFFIX = ".sha256";
    private static final String PARTIAL_SUFFIX = ".partial";
    private static final DateTimeFormatter FILE_TIMESTAMP = DateTimeFormatter
            .ofPattern("uuuu-MM-dd_HH-mm-ss'Z'")
            .withZone(ZoneOffset.UTC);
    private static final int MAXIMUM_NAME_SEGMENT_BYTES = 64;
    private static final Pattern FILENAME = Pattern.compile(
            "(?:[0-9]{8}T[0-9]{9}Z_"
                    + "|[0-9]{4}-[0-9]{2}-[0-9]{2}_[0-9]{2}-[0-9]{2}-[0-9]{2}Z - [^\\r\\n/\\\\]+ - )"
                    + "([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\.zip");

    static ManagedZipArchive of(Path root, BackupManifest manifest) {
        return new ManagedZipArchive(
                manifest.worldId(),
                manifest.backupId(),
                root.resolve(manifest.worldId().toString()).resolve(filename(manifest)));
    }

    static ManagedZipArchive resolve(Path root, Path archivePath) throws ZipBackupException {
        Path archive = archivePath.toAbsolutePath().normalize();
        Path folder = archive.getParent();
        Optional<BackupId> backupId = backupId(archive.getFileName().toString());
        if (folder == null || !root.equals(folder.getParent()) || backupId.isEmpty()) {
            throw new ZipBackupException("The file " + archive + " is not a WorldArchive ZIP backup in " + root + ".");
        }
        try {
            return new ManagedZipArchive(WorldId.parse(folder.getFileName().toString()), backupId.get(), archive);
        } catch (IllegalArgumentException exception) {
            throw new ZipBackupException(
                    "The file " + archive + " is not in the folder of a world in " + root + ".", exception);
        }
    }

    static Optional<BackupId> backupId(String filename) {
        Matcher matcher = FILENAME.matcher(filename);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(BackupId.parse(matcher.group(1)));
        } catch (IllegalArgumentException nilIdentifier) {
            return Optional.empty();
        }
    }

    static String filename(BackupManifest manifest) {
        String description = manifest.label().orElseGet(() -> switch (manifest.trigger()) {
            case MANUAL -> "Manual";
            case WORLD_EXIT -> "World Exit";
            case SCHEDULED -> "Scheduled";
        });
        return FILE_TIMESTAMP.format(manifest.createdAt())
                + " - " + filenameSegment(manifest.worldName(), "World")
                + " - " + filenameSegment(description, "Backup")
                + " - " + manifest.backupId() + ".zip";
    }

    boolean names(BackupManifest manifest) {
        return manifest.worldId().equals(worldId) && manifest.backupId().equals(backupId);
    }

    Path folder() {
        return archive.getParent();
    }

    String name() {
        return archive.getFileName().toString();
    }

    Path checksum() {
        return archive.resolveSibling(name() + CHECKSUM_SUFFIX);
    }

    Path partial() {
        return archive.resolveSibling(name() + PARTIAL_SUFFIX);
    }

    Path checksumPartial() {
        return archive.resolveSibling(name() + CHECKSUM_SUFFIX + PARTIAL_SUFFIX);
    }

    /** Recovery and import recompute the names of stored archives, so the result must never change. */
    private static String filenameSegment(String value, String fallback) {
        String sanitized = value
                .replaceAll("[<>:\"/\\\\|?*\\p{Cntrl}]", " ")
                .replaceAll("\\s+", " ")
                .strip()
                .replaceAll("[. ]+$", "");
        if (sanitized.isBlank() || SensitiveDataRedactor.containsSensitiveData(sanitized)) {
            return fallback;
        }
        if (sanitized.getBytes(StandardCharsets.UTF_8).length > MAXIMUM_NAME_SEGMENT_BYTES) {
            sanitized = truncateUtf8(sanitized).replaceAll("[. ]+$", "");
        }
        return sanitized.isBlank() ? fallback : sanitized;
    }

    private static String truncateUtf8(String value) {
        int end = value.length();
        while (value.substring(0, end).getBytes(StandardCharsets.UTF_8).length > MAXIMUM_NAME_SEGMENT_BYTES) {
            end = value.offsetByCodePoints(end, -1);
        }
        return value.substring(0, end);
    }
}
