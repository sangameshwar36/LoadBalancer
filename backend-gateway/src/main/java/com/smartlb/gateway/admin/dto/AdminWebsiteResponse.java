package com.smartlb.gateway.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.smartlb.gateway.domain.RoutingStrategy;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.monitoring.dto.MetricValues;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** One website of any tenant, with its owner and its whole pool, for {@code GET /api/admin/websites}. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AdminWebsiteResponse(
        UUID id,
        String name,
        String domainHost,
        RoutingStrategy routingStrategy,
        @JsonProperty("isActive") boolean isActive,
        UUID customerId,
        String customerName,
        String customerEmail,
        long serverCount,
        long healthyServerCount,
        long totalRequests,
        List<Server> servers,
        Instant createdAt) {

    /**
     * {@code metricsSource}: {@code SMOOTHED}, {@code RAW} or null (never sampled), as in
     * {@code GET /api/websites/{id}/metrics/latest}. {@code routedRequests}: forward attempts since gateway start.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Server(
            UUID id,
            String serverName,
            String baseUrl,
            ServerStatus status,
            double aiScore,
            int consecutiveFailures,
            Instant lastCheckedAt,
            long routedRequests,
            String metricsSource,
            MetricValues metrics) {
    }
}
