package com.smartlb.gateway.proxy.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.smartlb.gateway.domain.RoutingStrategy;
import com.smartlb.gateway.domain.ServerStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Traffic counters of one website since {@code since} (gateway start or first request), for dashboard charts.
 * {@code percentage} is the server's share of all forward attempts on the website's current servers.
 * {@code totalRequests = acceptedRequests + rejectedRateLimited}; {@code successfulResponses} and
 * {@code failedResponses} split the accepted ones.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record WebsiteTrafficResponse(
        UUID websiteId,
        String websiteName,
        String domainHost,
        RoutingStrategy routingStrategy,
        Instant since,
        long totalRequests,
        long acceptedRequests,
        long successfulResponses,
        long failedResponses,
        long retriedRequests,
        long rejectedRateLimited,
        long totalRoutedAttempts,
        List<ServerTraffic> servers) {

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ServerTraffic(
            UUID serverId,
            String serverName,
            ServerStatus status,
            double aiScore,
            long routedRequests,
            long failedAttempts,
            double percentage) {
    }
}
