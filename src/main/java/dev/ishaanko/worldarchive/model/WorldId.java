package dev.ishaanko.worldarchive.model;

import java.util.UUID;

public record WorldId(UUID value) implements Comparable<WorldId> {
    public static final int DISPLAY_CODE_LENGTH = 6;

    public WorldId {
        if (value.getMostSignificantBits() == 0L && value.getLeastSignificantBits() == 0L) {
            throw new IllegalArgumentException("World ID must not be the nil UUID");
        }
    }

    public static WorldId create() {
        return new WorldId(UUID.randomUUID());
    }

    public static WorldId parse(String value) {
        return new WorldId(UUID.fromString(value));
    }

    public String displayCode() {
        return toString().substring(0, DISPLAY_CODE_LENGTH);
    }

    @Override
    public int compareTo(WorldId other) {
        return value.compareTo(other.value);
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
