package com.smartlb.gateway.monitoring;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Settings of the metric poller / health monitor ({@code smartlb.poller.*}).
 *
 * @param enabled                 run the scheduled jobs (5 s poll tick, retention pruning)
 * @param intervalMs              fixed delay between scheduled poll ticks
 * @param requestThreshold        routed requests on one website that trigger an extra cycle
 * @param minRequestTriggerGap    debounce: request-triggered cycles of one website at least this far apart
 * @param healthTimeout           timeout of {@code GET baseUrl + healthEndpoint}
 * @param metricsTimeout          timeout of {@code GET baseUrl + metricsEndpoint}
 * @param failureThreshold        consecutive health failures that open the circuit
 * @param emaAlpha                weight of the newest sample in the exponential moving average
 * @param historySamples          raw samples per server sent to ml-engine for trend detection
 * @param retention               metric logs older than this are pruned
 * @param retentionPruneIntervalMs how often pruning runs
 * @param httpThreads             parallel backend probes
 * @param cycleThreads            parallel website cycles
 */
@Validated
@ConfigurationProperties(prefix = "smartlb.poller")
public record PollerProperties(
        boolean enabled,
        @Min(100) long intervalMs,
        @Min(1) int requestThreshold,
        @NotNull Duration minRequestTriggerGap,
        @NotNull Duration healthTimeout,
        @NotNull Duration metricsTimeout,
        @Min(1) int failureThreshold,
        @DecimalMin("0.0") @DecimalMax("1.0") double emaAlpha,
        @Min(0) int historySamples,
        @NotNull Duration retention,
        @Min(1000) long retentionPruneIntervalMs,
        @Min(1) int httpThreads,
        @Min(1) int cycleThreads) {
}
