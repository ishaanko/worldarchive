package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;

public final class StoragePolicyInput {
    private static final BigDecimal GIBIBYTE = BigDecimal.valueOf(1_073_741_824L);

    private StoragePolicyInput() {
    }

    public static Optional<StoragePolicy> parse(String limit, String daily, String weekly, String monthly) {
        try {
            String gibibytes = limit.strip().replace(',', '.');
            long budgetBytes = gibibytes.isEmpty() ? 0 : bytes(new BigDecimal(gibibytes));
            return Optional.of(new StoragePolicy(
                    budgetBytes,
                    Integer.parseInt(daily.strip()),
                    Integer.parseInt(weekly.strip()),
                    Integer.parseInt(monthly.strip())));
        } catch (ArithmeticException | IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    /** The shortest number that gives the same limit again, so saving without an edit changes nothing. */
    public static String limitText(StoragePolicy policy) {
        if (!policy.budgetEnabled()) {
            return "";
        }
        BigDecimal exact = BigDecimal.valueOf(policy.budgetBytes()).divide(GIBIBYTE);
        int decimals = 0;
        while (bytes(exact.setScale(decimals, RoundingMode.HALF_UP)) != policy.budgetBytes()) {
            decimals++;
        }
        return exact.setScale(decimals, RoundingMode.HALF_UP).toPlainString();
    }

    private static long bytes(BigDecimal gibibytes) {
        return gibibytes.multiply(GIBIBYTE).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }
}
