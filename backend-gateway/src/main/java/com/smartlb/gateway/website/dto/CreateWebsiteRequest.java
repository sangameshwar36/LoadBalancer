package com.smartlb.gateway.website.dto;

import com.smartlb.gateway.domain.RoutingStrategy;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * {@code domainHost} is normalized server-side ("HTTP://Sample-CLG.local:80/x" becomes "sample-clg.local").
 * {@code routingStrategy} defaults to {@code AI_WEIGHTED}.
 */
public record CreateWebsiteRequest(
        @NotBlank @Size(max = 100) String name,
        @NotBlank @Size(max = 2048) String domainHost,
        RoutingStrategy routingStrategy) {
}
