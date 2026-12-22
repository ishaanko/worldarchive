package dev.ishaanko.worldarchive.model;

public record GameVersionStamp(String name, int dataVersion) {
    public static final int MAXIMUM_NAME_LENGTH = 64;

    public GameVersionStamp {
        SafeText.require(name, "name", MAXIMUM_NAME_LENGTH);
        if (!name.equals(name.strip())) {
            throw new IllegalArgumentException("name must not have leading or trailing whitespace");
        }
        if (dataVersion <= 0) {
            throw new IllegalArgumentException("dataVersion must be positive");
        }
    }

    public boolean isOlderThan(GameVersionStamp other) {
        return dataVersion < other.dataVersion;
    }

    public boolean isSameDataVersionAs(GameVersionStamp other) {
        return dataVersion == other.dataVersion;
    }

    public String displayName() {
        return name;
    }
}
