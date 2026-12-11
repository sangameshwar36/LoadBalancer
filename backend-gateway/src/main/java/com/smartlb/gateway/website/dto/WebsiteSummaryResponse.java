package com.smartlb.gateway.website.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.smartlb.gateway.domain.RoutingStrategy;
import com.smartlb.gateway.domain.Website;

import java.time.Instant;
import java.util.UUID;

/** List-view item for {@code GET /api/websites}. */
public record WebsiteSummaryResponse(
        UUID id,
        String name,
        String domainHost,
        RoutingStrategy routingStrategy,
        @JsonProperty("isActive") boolean isActive,
        boolean autoscalingEnabled,
        int minActiveServers,
        int maxActiveServers,
        int cooldownSeconds,
        Integer requestsPerSecond,
        Integer burstCapacity,
        Integer perClientRequestsPerSecond,
        Integer perClientBurstCapacity,
        long serverCount,
        long healthyServerCount,
        Instant createdAt,
        Instant updatedAt) {

    public static WebsiteSummaryResponse from(Website w, long serverCount, long healthyServerCount) {
        return new WebsiteSummaryResponse(w.getId(), w.getName(), w.getDomainHost(), w.getRoutingStrategy(),
                w.getIsActive(), w.isAutoscalingEnabled(), w.getMinActiveServers(), w.getMaxActiveServers(),
                w.getCooldownSeconds(), w.getRequestsPerSecond(), w.getBurstCapacity(),
                w.getPerClientRequestsPerSecond(), w.getPerClientBurstCapacity(), serverCount, healthyServerCount, w.getCreatedAt(), w.getUpdatedAt());
    }
}
