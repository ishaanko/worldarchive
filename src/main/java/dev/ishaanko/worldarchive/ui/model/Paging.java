package dev.ishaanko.worldarchive.ui.model;

import java.util.List;

public record Paging(int pageIndex, int pageCount, int pageSize) {
    /** The requested page, moved to the last page when it is past the end. */
    public static Paging of(int itemCount, int pageSize, int requestedPage) {
        int size = Math.max(1, pageSize);
        int count = Math.max(1, Math.ceilDiv(itemCount, size));
        return new Paging(Math.clamp(requestedPage, 0, count - 1), count, size);
    }

    public boolean hasPrevious() {
        return pageIndex > 0;
    }

    public boolean hasNext() {
        return pageIndex + 1 < pageCount;
    }

    public <T> List<T> slice(List<T> items) {
        int first = Math.min(items.size(), pageIndex * pageSize);
        return items.subList(first, Math.min(items.size(), first + pageSize));
    }
}
