package com.smartlb.gateway.monitoring;

import java.time.Instant;

/** Metric values (raw or EMA-smoothed). Any field may be null = unknown. */
public record SmoothedMetrics(
        Double cpuUsage,
        Double memoryUsage,
        Double responseTimeMs,
        Integer activeConnections,
        Double errorRate,
        Instant recordedAt) {
}
