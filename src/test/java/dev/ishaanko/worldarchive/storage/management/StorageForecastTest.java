package dev.ishaanko.worldarchive.storage.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

final class StorageForecastTest {
    private static final Instant NOW = Instant.parse("2026-07-31T12:00:00Z");

    @Test
    void usesTheMedianGrowthRateForTheEstimate() {
        StorageForecast forecast = StorageForecast.of(
                policy(1_000),
                700,
                NOW,
                List.of(
                        sample(NOW.minus(Duration.ofDays(10)), 100),
                        sample(NOW.minus(Duration.ofDays(5)), 300),
                        sample(NOW, 700)));

        assertEquals(StorageForecast.State.ESTIMATED, forecast.state());
        assertEquals(5, forecast.daysRemaining().orElseThrow());
    }

    @Test
    void reportsStableStorageWhenTheMedianDoesNotGrow() {
        StorageForecast forecast = StorageForecast.of(
                policy(1_000),
                400,
                NOW,
                List.of(
                        sample(NOW.minus(Duration.ofDays(10)), 500),
                        sample(NOW.minus(Duration.ofDays(5)), 450),
                        sample(NOW, 400)));

        assertEquals(StorageForecast.State.STABLE, forecast.state());
        assertTrue(forecast.daysRemaining().isEmpty());
    }

    @Test
    void ignoresSamplesOutsideTheForecastWindow() {
        StorageForecast forecast = StorageForecast.of(
                policy(1_000),
                400,
                NOW,
                List.of(
                        sample(NOW.minus(Duration.ofDays(31)), 100),
                        sample(NOW.plus(Duration.ofDays(1)), 900),
                        sample(NOW, 400)));

        assertEquals(StorageForecast.State.LEARNING, forecast.state());
        assertTrue(forecast.daysRemaining().isEmpty());
    }

    private static StoragePolicy policy(long budgetBytes) {
        return new StoragePolicy(budgetBytes, 7, 4, 12);
    }

    private static StorageForecast.Sample sample(Instant measuredAt, long bytes) {
        return new StorageForecast.Sample(measuredAt, bytes);
    }
}
