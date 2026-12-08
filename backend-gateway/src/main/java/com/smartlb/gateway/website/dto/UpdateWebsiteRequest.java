package com.smartlb.gateway.website.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.smartlb.gateway.common.validation.NullOrNotBlank;
import com.smartlb.gateway.domain.RoutingStrategy;
import jakarta.validation.constraints.Size;

/** Partial update: omitted ({@code null}) fields are left unchanged. */
public record UpdateWebsiteRequest(
        @NullOrNotBlank @Size(max = 100) String name,
        @NullOrNotBlank @Size(max = 2048) String domainHost,
        RoutingStrategy routingStrategy,
        @JsonProperty("isActive") Boolean isActive) {
}
