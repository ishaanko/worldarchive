package dev.ishaanko.worldarchive.core;

import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.OperationPhase;
import dev.ishaanko.worldarchive.model.OperationProgress;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Combines the progress of several destinations into one value that never goes back. */
final class DestinationProgressAggregator {
    static final String WRITING_MESSAGE = "Writing backup destinations";

    private static final long FALLBACK_TOTAL_UNITS = 1_000L;

    private final Set<DestinationType> destinations;

    private final long totalUnits;

    private final Map<DestinationType, Double> fractions = new ConcurrentHashMap<>();

    private final AtomicLong reportedUnits = new AtomicLong();

    DestinationProgressAggregator(Collection<DestinationType> destinations, long sourceByteCount) {
        this.destinations = Set.copyOf(destinations);
        this.totalUnits = sourceByteCount > 0 ? sourceByteCount : FALLBACK_TOTAL_UNITS;
    }

    boolean aggregates() {
        return destinations.size() > 1;
    }

    long totalUnits() {
        return totalUnits;
    }

    long accept(DestinationType destination, OperationProgress progress) {
        fractions.put(destination, fractionOf(progress));
        double combined = 0;
        for (double fraction : fractions.values()) {
            combined += fraction;
        }
        long candidate = Math.round(combined / destinations.size() * totalUnits);
        return reportedUnits.accumulateAndGet(Math.clamp(candidate, 0, totalUnits), Math::max);
    }

    private static double fractionOf(OperationProgress progress) {
        if (progress.phase() == OperationPhase.COMPLETE || progress.phase() == OperationPhase.FAILED) {
            return 1;
        }
        return Math.clamp(progress.fraction().orElse(0), 0, 1);
    }
}
