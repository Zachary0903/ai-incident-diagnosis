package com.incidentlab.agent.agent;

import java.util.Map;

/**
 * List prices in USD per million tokens, for cost estimates in run logs only (billing is
 * authoritative). Cache writes are the 5-minute TTL rate.
 */
final class Pricing {

    record Rates(double input, double output, double cacheWrite, double cacheRead) {
    }

    private static final Map<String, Rates> RATES = Map.of(
            "claude-sonnet-5-5", new Rates(2.00, 10.00, 2.50, 0.10),
            "claude-opus-5-5", new Rates(4.00, 20.00, 5.00, 0.20),
            "claude-haiku-5-5", new Rates(0.10, 0.50, 0.125, 0.01),
            "claude-sonnet-5", new Rates(2.00, 10.00, 2.50, 0.20));

    private Pricing() {
    }

    /** Estimated cost, or NaN for a model without a known price. */
    static double estimateUsd(String model, long input, long output, long cacheWrite, long cacheRead) {
        Rates r = RATES.get(model);
        if (r == null) {
            return Double.NaN;
        }
        return (input * r.input() + output * r.output() + cacheWrite * r.cacheWrite() + cacheRead * r.cacheRead()) / 1_000_000.0;
    }
}
