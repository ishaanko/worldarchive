package dev.ishaanko.worldarchive.runtime;

import java.util.List;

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
