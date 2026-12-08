package com.smartlb.gateway.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * CONTRACTS.md §1 — body returned by a backend server's {@code GET /metrics}.
 * Unknown fields are ignored so backends may expose extra data.
 *
 * <p>Common alias field names are accepted as fallbacks when the standard name is absent:
 * {@code cpu_usage_percent}, {@code memory_usage_percent}, {@code avg_response_time_ms} and
 * {@code active_connections}. If {@code error_rate} is absent it is computed as
 * {@code total_errors / total_requests} when both are present and {@code total_requests > 0},
 * otherwise it is {@code 0.0}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BackendMetricsPayload(
        @JsonProperty("cpu_usage") Double cpuUsage,
        @JsonProperty("memory_usage") Double memoryUsage,
        @JsonProperty("response_time_ms") Double responseTimeMs,
        @JsonProperty("active_requests") Integer activeRequests,
        @JsonProperty("error_rate") Double errorRate,
        @JsonProperty("timestamp") Instant timestamp) {

    /** JSON entry point: standard names win, aliases fill in when the standard name is missing. */
    @JsonCreator
    public static BackendMetricsPayload fromJson(
            @JsonProperty("cpu_usage") Double cpuUsage,
            @JsonProperty("cpu_usage_percent") Double cpuUsagePercent,
            @JsonProperty("memory_usage") Double memoryUsage,
            @JsonProperty("memory_usage_percent") Double memoryUsagePercent,
            @JsonProperty("response_time_ms") Double responseTimeMs,
            @JsonProperty("avg_response_time_ms") Double avgResponseTimeMs,
            @JsonProperty("active_requests") Integer activeRequests,
            @JsonProperty("active_connections") Integer activeConnections,
            @JsonProperty("error_rate") Double errorRate,
            @JsonProperty("total_errors") Double totalErrors,
            @JsonProperty("total_requests") Double totalRequests,
            @JsonProperty("timestamp") Instant timestamp) {
        return new BackendMetricsPayload(
                firstNonNull(cpuUsage, cpuUsagePercent),
                firstNonNull(memoryUsage, memoryUsagePercent),
                firstNonNull(responseTimeMs, avgResponseTimeMs),
                firstNonNull(activeRequests, activeConnections),
                errorRate != null ? errorRate : computeErrorRate(totalErrors, totalRequests),
                timestamp);
    }

    private static double computeErrorRate(Double totalErrors, Double totalRequests) {
        if (totalErrors == null || totalRequests == null || totalRequests <= 0) {
            return 0.0;
        }
        return totalErrors / totalRequests;
    }

    private static <T> T firstNonNull(T primary, T fallback) {
        return primary != null ? primary : fallback;
    }
}
