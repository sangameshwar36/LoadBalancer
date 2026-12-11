package com.smartlb.gateway.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * {@code GET /api/admin/overview}: platform-wide totals across every tenant.
 * {@code unhealthy} = degraded + down + circuitOpen. Traffic counters are in memory and restart with the gateway
 * ({@code since}, null before the first routed request).
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AdminOverviewResponse(
        long totalCustomers,
        long totalAdmins,
        long totalWebsites,
        long activeWebsites,
        Servers servers,
        Traffic traffic,
        Instant generatedAt) {

    /** {@code draining} / {@code paused}: parked by autoscaling (standby capacity, not unhealthy). */
    public record Servers(long total, long healthy, long degraded, long down, long circuitOpen, long unhealthy,
                          long draining, long paused) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Traffic(Instant since, long totalRequests, long acceptedRequests, long successfulResponses,
                          long failedResponses, long retriedRequests, long rejectedRateLimited) {
    }
}
