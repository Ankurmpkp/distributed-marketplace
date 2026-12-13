package dev.ankur.marketplace.payment;

/**
 * Knobs for simulating a flaky payment provider, so the order service's circuit breaker and
 * compensation paths can be exercised in demos and load tests.
 *
 * @param latencyMs   added delay per charge
 * @param failureRate fraction of charges that fail with a 503 (provider error)
 * @param down        when true every call fails immediately
 */
public record FaultConfig(long latencyMs, double failureRate, boolean down) {}
