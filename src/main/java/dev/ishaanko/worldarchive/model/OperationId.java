package dev.ishaanko.worldarchive.model;

import java.util.UUID;

public record OperationId(UUID value) {
    public static OperationId create() {
        return new OperationId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
