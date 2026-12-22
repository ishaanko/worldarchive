package dev.ishaanko.worldarchive.model;

import java.util.UUID;

public record BackupId(UUID value) implements Comparable<BackupId> {
    public BackupId {
        if (value.getMostSignificantBits() == 0L && value.getLeastSignificantBits() == 0L) {
            throw new IllegalArgumentException("Backup ID must not be the nil UUID");
        }
    }

    public static BackupId create() {
        return new BackupId(UUID.randomUUID());
    }

    public static BackupId parse(String value) {
        return new BackupId(UUID.fromString(value));
    }

    @Override
    public int compareTo(BackupId other) {
        return value.compareTo(other.value);
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
