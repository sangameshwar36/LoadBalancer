package com.smartlb.gateway.domain;

public enum ServerStatus {
    HEALTHY,
    DEGRADED,
    DOWN,
    CIRCUIT_OPEN;

    /** Whether the reverse proxy may send traffic to a server in this state. */
    public boolean isRoutable() {
        return this == HEALTHY || this == DEGRADED;
    }
}
