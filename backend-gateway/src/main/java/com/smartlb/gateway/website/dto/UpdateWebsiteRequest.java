package com.smartlb.gateway.website.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.smartlb.gateway.common.validation.NullOrNotBlank;
import com.smartlb.gateway.domain.RoutingStrategy;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/** Partial update: omitted ({@code null}) fields are left unchanged. {@code minActiveServers <= maxActiveServers}. */
public record UpdateWebsiteRequest(
        @NullOrNotBlank @Size(max = 100) String name,
        @NullOrNotBlank @Size(max = 2048) String domainHost,
        RoutingStrategy routingStrategy,
        @JsonProperty("isActive") Boolean isActive,
        Boolean autoscalingEnabled,
        @Min(1) @Max(256) Integer minActiveServers,
        @Min(1) @Max(256) Integer maxActiveServers,
        @Min(0) @Max(3600) Integer cooldownSeconds) {

    /** Pre-autoscaling shape, kept for callers that only touch the basic fields. */
    public UpdateWebsiteRequest(String name, String domainHost, RoutingStrategy routingStrategy, Boolean isActive) {
        this(name, domainHost, routingStrategy, isActive, null, null, null, null);
    }
}
