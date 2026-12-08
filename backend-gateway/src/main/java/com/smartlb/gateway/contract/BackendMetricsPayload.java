package com.smartlb.gateway.contract;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * CONTRACTS.md §1 — body returned by a backend server's {@code GET /metrics}.
 * Unknown fields are ignored so backends may expose extra data.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BackendMetricsPayload(
        @JsonProperty("cpu_usage") Double cpuUsage,
        @JsonProperty("memory_usage") Double memoryUsage,
        @JsonProperty("response_time_ms") Double responseTimeMs,
        @JsonProperty("active_requests") Integer activeRequests,
        @JsonProperty("error_rate") Double errorRate,
        @JsonProperty("timestamp") Instant timestamp) {
}
