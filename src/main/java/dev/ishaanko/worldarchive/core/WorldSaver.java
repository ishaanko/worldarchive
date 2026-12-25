package dev.ishaanko.worldarchive.core;

import java.io.IOException;
import java.util.Optional;

/** Asked before every attempt to copy a world. */
@FunctionalInterface
public interface WorldSaver {
    WorldSaver CLOSED_WORLD = Optional::empty;

    /** The open world's files as a full save left them; empty when the world is closed. */
    Optional<WorldTree> save() throws IOException, InterruptedException;
}
