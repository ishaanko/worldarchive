package dev.ishaanko.worldarchive.ui.model;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** The browser's sort orders, and the filter box that goes with them. */
public enum BackupSort {
    NEWEST("screen.worldarchive.browser.sort.newest", Order.NEWEST_FIRST),
    OLDEST("screen.worldarchive.browser.sort.oldest", Comparator.comparing(BackupRow::createdAt)),
    LABEL("screen.worldarchive.browser.sort.label",
            Comparator.comparing((BackupRow row) -> row.label().orElse(""), String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Order.NEWEST_FIRST)),
    SIZE_DESCENDING("screen.worldarchive.browser.sort.largest",
            Comparator.comparingLong(BackupRow::logicalSizeBytes).reversed().thenComparing(Order.NEWEST_FIRST)),
    CHANGED_FILES_DESCENDING("screen.worldarchive.browser.sort.most_changed",
            Comparator.comparingLong(BackupRow::changedFileCount).reversed().thenComparing(Order.NEWEST_FIRST));

    private final String key;
    private final Comparator<BackupRow> order;

    BackupSort(String key, Comparator<BackupRow> order) {
        this.key = key;
        this.order = order.thenComparing(BackupRow::backupId);
    }

    public String key() {
        return key;
    }

    /**
     * The rows whose label contains the text, whose trigger reads like it (such as {@code world exit}) or whose ID
     * starts with it, in this order. Case and surrounding spaces do not count.
     */
    public List<BackupRow> apply(List<BackupRow> rows, String filter) {
        String text = filter.strip().toLowerCase(Locale.ROOT);
        return rows.stream()
                .filter(row -> text.isEmpty()
                        || row.label().orElse("").toLowerCase(Locale.ROOT).contains(text)
                        || row.trigger().name().replace('_', ' ').toLowerCase(Locale.ROOT).contains(text)
                        || row.backupId().toString().startsWith(text))
                .sorted(order)
                .toList();
    }

    // Enum constants cannot read a static field of their own enum while they are built.
    private static final class Order {
        private static final Comparator<BackupRow> NEWEST_FIRST =
                Comparator.comparing(BackupRow::createdAt, Comparator.reverseOrder());
    }
}
