package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.WorldId;

/** One operation at a time per world. This is not the save gate, which pauses the open world's autosave. */
@FunctionalInterface
public interface WorldOperationGate {
    Permit enter(WorldId worldId) throws InterruptedException;

    /** Closing twice does nothing. */
    @FunctionalInterface
    interface Permit extends AutoCloseable {
        @Override
        void close();
    }
}
