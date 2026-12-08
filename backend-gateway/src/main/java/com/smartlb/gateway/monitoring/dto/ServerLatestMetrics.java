package com.smartlb.gateway.monitoring.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.smartlb.gateway.domain.ServerStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * Live view of one backend. {@code metricsSource}: {@code SMOOTHED} (EMA used for scoring),
 * {@code RAW} (last stored sample, e.g. right after a restart) or null (never sampled).
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ServerLatestMetrics(
        UUID serverId,
        String serverName,
        String baseUrl,
        ServerStatus status,
        double aiScore,
        int consecutiveFailures,
        Instant lastCheckedAt,
        String metricsSource,
        MetricValues metrics) {
}
