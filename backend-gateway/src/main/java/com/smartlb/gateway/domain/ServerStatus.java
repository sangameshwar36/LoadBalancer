package com.smartlb.gateway.domain;

public enum ServerStatus {
    HEALTHY,
    DEGRADED,
    DOWN,
    CIRCUIT_OPEN,
    /** Autoscaling scale-down in progress: no new requests, in-flight ones finish (CONTRACTS.md §8). */
    DRAINING,
    /** Parked standby capacity: not routed, not probed, {@code aiScore = 0} until woken. */
    PAUSED;

    /** Whether the reverse proxy may send traffic to a server in this state. */
    public boolean isRoutable() {
        return this == HEALTHY || this == DEGRADED;
    }

    /** Failed states owned by the health checks / circuit breaker (recovered by a passing probe). */
    public boolean isFailed() {
        return this == DOWN || this == CIRCUIT_OPEN;
    }

    /** Lifecycle states owned by the autoscaler / manual pause; never probed or scored. */
    public boolean isParked() {
        return this == DRAINING || this == PAUSED;
    }
}
