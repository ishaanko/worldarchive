package dev.ishaanko.worldarchive.core;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;
import java.util.function.Predicate;

/** Short-lived confirmations, one per key; each can be claimed only once. */
public final class ConfirmationLedger<K, V> {
    private final ConcurrentMap<K, V> entries = new ConcurrentHashMap<>();

    private final Function<V, Instant> expiryOf;

    public ConfirmationLedger(Function<V, Instant> expiryOf) {
        this.expiryOf = expiryOf;
    }

    public void expireStaleEntries(Instant now) {
        entries.forEach((key, value) -> {
            if (!now.isBefore(expiryOf.apply(value))) {
                entries.remove(key, value);
            }
        });
    }

    public void put(K key, V value) {
        entries.put(key, value);
    }

    public Optional<V> claimMatching(Instant now, Predicate<V> matcher) {
        expireStaleEntries(now);
        for (Map.Entry<K, V> entry : entries.entrySet()) {
            V value = entry.getValue();
            if (matcher.test(value) && entries.remove(entry.getKey(), value)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }
}
