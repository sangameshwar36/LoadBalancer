package com.smartlb.gateway.domain;

public enum RoutingStrategy {
    /** Weighted selection driven by the ml-engine aiScore of each backend. */
    AI_WEIGHTED,
    /** Plain round robin across routable backends (fallback / baseline). */
    ROUND_ROBIN
}
