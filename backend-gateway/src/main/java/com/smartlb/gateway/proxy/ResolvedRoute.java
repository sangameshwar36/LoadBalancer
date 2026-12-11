package com.smartlb.gateway.proxy;

import com.smartlb.gateway.domain.RoutingStrategy;
import com.smartlb.gateway.ratelimit.RateLimitPolicy;

import java.util.List;
import java.util.UUID;

/**
 * A website resolved from the {@code Host} header plus its candidate backends ({@code HEALTHY}/{@code DEGRADED}),
 * sorted by server name so round robin cycles in a stable order.
 */
public record ResolvedRoute(UUID websiteId, String websiteName, RoutingStrategy strategy,
                            List<RouteTarget> candidates, RateLimitPolicy rateLimit) {

    public ResolvedRoute {
        rateLimit = rateLimit == null ? RateLimitPolicy.NONE : rateLimit;
    }

    /** Without rate limits. */
    public ResolvedRoute(UUID websiteId, String websiteName, RoutingStrategy strategy, List<RouteTarget> candidates) {
        this(websiteId, websiteName, strategy, candidates, RateLimitPolicy.NONE);
    }
}
