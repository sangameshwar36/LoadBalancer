package com.smartlb.gateway.monitoring.dto;

import java.util.List;
import java.util.UUID;

/** Raw samples per server, oldest first (chart-ready). {@code limit} applies per server. */
public record WebsiteMetricHistoryResponse(UUID websiteId, int limit, List<ServerHistory> servers) {

    public record ServerHistory(UUID serverId, String serverName, List<MetricValues> samples) {
    }
}
