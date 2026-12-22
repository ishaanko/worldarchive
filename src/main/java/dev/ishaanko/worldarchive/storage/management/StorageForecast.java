package dev.ishaanko.worldarchive.storage.management;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalLong;

public record StorageForecast(State state, OptionalLong daysRemaining) {
    private static final Duration WINDOW = Duration.ofDays(30);
    private static final Duration MINIMUM_SPAN = Duration.ofDays(7);

    public enum State {
        DISABLED,
        LEARNING,
        STABLE,
        ESTIMATED,
        REACHED
    }

    record Sample(Instant measuredAt, long bytes) {
        Sample {
            if (bytes < 0) {
                throw new IllegalArgumentException("Storage sample bytes must not be negative");
            }
        }
    }

    static StorageForecast of(StoragePolicy policy, long currentBytes, Instant now, List<Sample> history) {
        if (!policy.budgetEnabled()) {
            return new StorageForecast(State.DISABLED, OptionalLong.empty());
        }
        if (currentBytes >= policy.budgetBytes()) {
            return new StorageForecast(State.REACHED, OptionalLong.empty());
        }
        Instant cutoff = now.minus(WINDOW);
        List<Sample> samples = history.stream()
                .filter(sample -> !sample.measuredAt().isAfter(now) && !sample.measuredAt().isBefore(cutoff))
                .sorted(Comparator.comparing(Sample::measuredAt))
                .toList();
        if (samples.size() < 2 || Duration.between(samples.getFirst().measuredAt(), samples.getLast().measuredAt())
                .compareTo(MINIMUM_SPAN) < 0) {
            return new StorageForecast(State.LEARNING, OptionalLong.empty());
        }
        double slope = medianPairwiseSlope(samples);
        if (slope <= 0) {
            return new StorageForecast(State.STABLE, OptionalLong.empty());
        }
        long days = Math.max(1, (long) Math.ceil((policy.budgetBytes() - currentBytes) / slope));
        return new StorageForecast(State.ESTIMATED, OptionalLong.of(days));
    }

    private static double medianPairwiseSlope(List<Sample> samples) {
        List<Double> slopes = new ArrayList<>();
        for (int first = 0; first < samples.size(); first++) {
            for (int second = first + 1; second < samples.size(); second++) {
                Sample earlier = samples.get(first);
                Sample later = samples.get(second);
                double days = Duration.between(earlier.measuredAt(), later.measuredAt()).toMillis()
                        / (double) Duration.ofDays(1).toMillis();
                if (days > 0) {
                    slopes.add((later.bytes() - earlier.bytes()) / days);
                }
            }
        }
        if (slopes.isEmpty()) {
            return 0;
        }
        slopes.sort(Double::compare);
        int middle = slopes.size() / 2;
        return slopes.size() % 2 == 0 ? (slopes.get(middle - 1) + slopes.get(middle)) / 2 : slopes.get(middle);
    }
}
