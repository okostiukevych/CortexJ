package io.cortexj.experiments;

import java.time.Duration;

/**
 * Retention and cleanup policy for {@link ExperimentStore} implementations (#200).
 */
public final class RetentionPolicy {

    private final int maxRuns;
    private final long maxAgeMillis;

    public RetentionPolicy(int maxRuns, Duration maxAge) {
        if (maxRuns < 0) {
            throw new IllegalArgumentException("maxRuns must be >= 0");
        }
        if (maxAge != null && maxAge.isNegative()) {
            throw new IllegalArgumentException("maxAge must not be negative");
        }
        if (maxAge != null && !maxAge.isZero() && maxAge.toMillis() == 0) {
            throw new IllegalArgumentException("Age must be at least one millisecond");
        }
        this.maxRuns = maxRuns;
        this.maxAgeMillis = maxAge == null ? 0L : maxAge.toMillis();
    }

    public static RetentionPolicy defaultPolicy() {
        return new RetentionPolicy(0, null);
    }

    public static RetentionPolicy keepLast(int maxRuns) {
        if (maxRuns <= 0) throw new IllegalArgumentException("keepLast requires a positive count");
        return new RetentionPolicy(maxRuns, null);
    }

    public int maxRuns() {
        return maxRuns;
    }

    public long maxAgeMillis() {
        return maxAgeMillis;
    }
}
