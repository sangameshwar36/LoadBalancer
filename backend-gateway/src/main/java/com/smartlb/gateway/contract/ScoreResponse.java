package com.smartlb.gateway.contract;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** CONTRACTS.md §2 — response of {@code POST {ml-engine}/score}. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ScoreResponse(
        @JsonProperty("request_id") UUID requestId,
        @JsonProperty("website_id") UUID websiteId,
        @JsonProperty("model_version") String modelVersion,
        @JsonProperty("scored_at") Instant scoredAt,
        @JsonProperty("scores") List<ServerScore> scores) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ServerScore(
            @JsonProperty("server_id") UUID serverId,
            @JsonProperty("score") double score,
            @JsonProperty("weight") double weight,
            @JsonProperty("recommended_status") String recommendedStatus,
            @JsonProperty("reason") String reason) {
    }
}
