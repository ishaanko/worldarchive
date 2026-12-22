package dev.ishaanko.worldarchive.model;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

public record ImportSourceId(UUID value) implements Comparable<ImportSourceId> {
    /** The same source gets the same ID, so importing it again changes nothing. The prefix is stored data. */
    public static ImportSourceId derived(String sourceIdentity) {
        if (sourceIdentity.isBlank()) {
            throw new IllegalArgumentException("sourceIdentity must not be blank");
        }
        return new ImportSourceId(UUID.nameUUIDFromBytes(
                ("WorldArchive import source\0" + sourceIdentity).getBytes(StandardCharsets.UTF_8)));
    }

    public static ImportSourceId parse(String value) {
        return new ImportSourceId(UUID.fromString(value));
    }

    @Override
    public int compareTo(ImportSourceId other) {
        return value.compareTo(other.value);
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
