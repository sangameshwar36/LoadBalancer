package com.smartlb.gateway.contract;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** CONTRACTS.md §2 — body of {@code POST {ml-engine}/score}. */
public record ScoreRequest(
        @JsonProperty("request_id") UUID requestId,
        @JsonProperty("website_id") UUID websiteId,
        @JsonProperty("routing_strategy") String routingStrategy,
        @JsonProperty("servers") List<ServerSnapshot> servers) {

    public record ServerSnapshot(
            @JsonProperty("server_id") UUID serverId,
            @JsonProperty("server_name") String serverName,
            @JsonProperty("status") String status,
            @JsonProperty("consecutive_failures") int consecutiveFailures,
            @JsonProperty("current_score") double currentScore,
            @JsonProperty("metrics") Metrics metrics,
            /* v1.1, optional: recent raw samples, oldest first, for trend detection. */
            @JsonProperty("history") List<Metrics> history) {
    }

    public record Metrics(
            @JsonProperty("cpu_usage") Double cpuUsage,
            @JsonProperty("memory_usage") Double memoryUsage,
            @JsonProperty("response_time_ms") Double responseTimeMs,
            @JsonProperty("active_requests") Integer activeRequests,
            @JsonProperty("error_rate") Double errorRate,
            @JsonProperty("recorded_at") Instant recordedAt) {
    }
}
