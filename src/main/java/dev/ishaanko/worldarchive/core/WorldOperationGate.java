package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.WorldId;

@FunctionalInterface
public interface WorldOperationGate {
    Permit enter(WorldId worldId) throws InterruptedException;

    @FunctionalInterface
    interface Permit extends AutoCloseable {
        @Override
        void close();
    }
}
