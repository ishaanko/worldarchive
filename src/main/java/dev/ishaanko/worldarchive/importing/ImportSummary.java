package dev.ishaanko.worldarchive.importing;

import dev.ishaanko.worldarchive.model.WorldId;
import java.util.Map;

public record ImportSummary(
        int added,
        int merged,
        int unchanged,
        int conflicts,
        int issues,
        Map<WorldId, String> connections) {
    public ImportSummary {
        connections = Map.copyOf(connections);
    }

    public String message() {
        return "Recovered " + (added + merged) + " backup(s); "
                + unchanged + " already indexed, " + conflicts + " conflict(s), "
                + issues + " issue(s)";
    }
}
