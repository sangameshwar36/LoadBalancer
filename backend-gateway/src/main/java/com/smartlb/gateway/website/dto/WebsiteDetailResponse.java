package com.smartlb.gateway.website.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.smartlb.gateway.domain.RoutingStrategy;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.server.dto.BackendServerResponse;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Full view for {@code GET /api/websites/{id}}, including the backend pool. */
public record WebsiteDetailResponse(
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
        List<BackendServerResponse> servers,
        Instant createdAt,
        Instant updatedAt) {

    public static WebsiteDetailResponse from(Website w, List<BackendServerResponse> servers) {
        long healthy = servers.stream().filter(s -> s.status() == ServerStatus.HEALTHY).count();
        return new WebsiteDetailResponse(w.getId(), w.getName(), w.getDomainHost(), w.getRoutingStrategy(),
                w.getIsActive(), w.isAutoscalingEnabled(), w.getMinActiveServers(), w.getMaxActiveServers(),
                w.getCooldownSeconds(), w.getRequestsPerSecond(), w.getBurstCapacity(),
                w.getPerClientRequestsPerSecond(), w.getPerClientBurstCapacity(), servers.size(), healthy, servers, w.getCreatedAt(), w.getUpdatedAt());
    }
}
