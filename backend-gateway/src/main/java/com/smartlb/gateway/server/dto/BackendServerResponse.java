package com.smartlb.gateway.server.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.ServerStatus;

import java.time.Instant;
import java.util.UUID;

/** Always serializes every field: {@code lastCheckedAt} is {@code null} until the first health check. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record BackendServerResponse(
        UUID id,
        UUID websiteId,
        String serverName,
        String baseUrl,
        String healthEndpoint,
        String metricsEndpoint,
        String containerName,
        ServerStatus status,
        double aiScore,
        int consecutiveFailures,
        Instant lastCheckedAt,
        Instant createdAt,
        Instant updatedAt) {

    /** {@code websiteId} is passed in so the lazy website proxy is never initialized. */
    public static BackendServerResponse from(BackendServer b, UUID websiteId) {
        return new BackendServerResponse(b.getId(), websiteId, b.getServerName(), b.getBaseUrl(),
                b.getHealthEndpoint(), b.getMetricsEndpoint(), b.getContainerName(), b.getStatus(), b.getAiScore(),
                b.getConsecutiveFailures(), b.getLastCheckedAt(), b.getCreatedAt(), b.getUpdatedAt());
    }
}
