package dev.ishaanko.worldarchive.importing;

import java.util.List;
import java.util.UUID;

public record ImportPreview(UUID token, Kind kind, List<ImportPreviewItem> items, List<String> issues) {
    public ImportPreview {
        items = List.copyOf(items);
        issues = List.copyOf(issues);
    }

    public long actionableCount() {
        return items.stream()
                .filter(item -> item.disposition() == ImportDisposition.ADD
                        || item.disposition() == ImportDisposition.MERGE)
                .count();
    }

    public enum Kind {
        GIT,
        ZIP,
        LOCAL_REBUILD
    }
}
