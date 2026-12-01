package io.jvmscope.core;

import java.util.concurrent.atomic.LongAdder;

/** Compares time spent in request/SQL hooks to the end-to-end time of those same requests. */
final class AdaptiveSampling {
    private final double budget;
    private final LongAdder requests = new LongAdder();
    private final LongAdder requestNanos = new LongAdder();
    private final LongAdder hookNanos = new LongAdder();
    private volatile int divisor = 1;
    private int healthyWindows;

    AdaptiveSampling(double budgetPercent) {
        if (!Double.isFinite(budgetPercent) || budgetPercent < 0 || budgetPercent > 100)
            throw new IllegalArgumentException("overhead_budget_pct must be between 0 and 100");
        budget = budgetPercent / 100;
    }

    double rate(double configuredRate) { return configuredRate / divisor; }

    void completed(long duration, long overhead) {
        if (budget == 0) return;
        requestNanos.add(duration);
        hookNanos.add(overhead);
        requests.increment();
    }

    // Only the reporter sampler calls this method. LongAdder totals are estimates at window boundaries.
    void adjust() {
        if (budget == 0 || requests.sum() < 16) return;
        requests.sumThenReset();
        long elapsed = requestNanos.sumThenReset();
        long overhead = hookNanos.sumThenReset();
        int previous = divisor;
        if (elapsed > 0 && overhead > elapsed * budget) {
            divisor = Math.min(16, divisor * 2);
            healthyWindows = 0;
        } else if (divisor > 1 && elapsed > 0 && overhead < elapsed * budget / 2) {
            if (++healthyWindows == 3) {
                divisor /= 2;
                healthyWindows = 0;
            }
        } else {
            healthyWindows = 0;
        }
        if (divisor != previous)
            System.err.println("[jvmscope] normal request sample rate scaled to 1/" + divisor + " of configured rate");
    }
}
