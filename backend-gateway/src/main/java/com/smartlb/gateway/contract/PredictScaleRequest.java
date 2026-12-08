package com.smartlb.gateway.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** CONTRACTS.md §7 — body of {@code POST {ml-engine}/predict-scale} (snake_case). */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PredictScaleRequest(
        @JsonProperty("request_id") UUID requestId,
        @JsonProperty("website_id") UUID websiteId,
        @JsonProperty("servers") List<Server> servers,
        @JsonProperty("rps_history") List<Double> rpsHistory,
        @JsonProperty("sample_interval_seconds") double sampleIntervalSeconds,
        @JsonProperty("lookahead_seconds") double lookaheadSeconds,
        @JsonProperty("min_active_servers") int minActiveServers,
        @JsonProperty("max_active_servers") int maxActiveServers,
        @JsonProperty("scheduled_events") List<Event> scheduledEvents,
        @JsonProperty("topology_changed_at") Instant topologyChangedAt,
        @JsonProperty("now") Instant now) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Server(
            @JsonProperty("server_id") UUID serverId,
            @JsonProperty("server_name") String serverName,
            @JsonProperty("status") String status,
            @JsonProperty("current_score") double currentScore,
            @JsonProperty("consecutive_failures") int consecutiveFailures,
            @JsonProperty("metrics") ScoreRequest.Metrics metrics,
            @JsonProperty("history") List<ScoreRequest.Metrics> history,
            @JsonProperty("baseline_response_time_ms") Double baselineResponseTimeMs) {
    }

    public record Event(
            @JsonProperty("event_name") String eventName,
            @JsonProperty("start_time") Instant startTime,
            @JsonProperty("end_time") Instant endTime,
            @JsonProperty("pre_warm_minutes") int preWarmMinutes,
            @JsonProperty("target_min_servers") int targetMinServers,
            @JsonProperty("expected_traffic_multiplier") double expectedTrafficMultiplier) {
    }
}
