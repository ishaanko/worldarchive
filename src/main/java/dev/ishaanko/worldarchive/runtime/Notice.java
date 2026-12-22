package dev.ishaanko.worldarchive.runtime;

import java.util.List;

/** A message about a backup that ran while no WorldArchive screen was open: a lang key and its arguments. */
public record Notice(Severity severity, String key, List<String> arguments) {
    public Notice {
        arguments = List.copyOf(arguments);
    }

    public enum Severity {
        SUCCESS,
        WARNING,
        ERROR
    }
}
