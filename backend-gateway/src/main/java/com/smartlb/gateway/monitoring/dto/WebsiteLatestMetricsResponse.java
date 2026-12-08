package com.smartlb.gateway.monitoring.dto;

import com.smartlb.gateway.domain.RoutingStrategy;

import java.util.List;
import java.util.UUID;

public record WebsiteLatestMetricsResponse(UUID websiteId, String domainHost, RoutingStrategy routingStrategy,
                                           List<ServerLatestMetrics> servers) {
}
