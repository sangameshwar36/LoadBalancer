package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.ServerStatus;

/**
 * Consecutive-failure / circuit-breaker state machine, applied to one health probe result.
 *
 * <pre>
 *  HEALTHY/DEGRADED --fail (n &lt; threshold)--&gt; DEGRADED, failures = n
 *  HEALTHY/DEGRADED --fail (n &gt;= threshold)--&gt; CIRCUIT_OPEN, aiScore = 0
 *  CIRCUIT_OPEN/DOWN --fail--&gt; unchanged (failures keep counting), aiScore = 0
 *  CIRCUIT_OPEN/DOWN --2xx (recovery probe)--&gt; HEALTHY, failures = 0
 *  HEALTHY/DEGRADED --2xx--&gt; failures = 0 (HEALTHY vs DEGRADED is then decided by scoring)
 *  DRAINING/PAUSED --any--&gt; unchanged (lifecycle states belong to the autoscaler; a failure still counts)
 * </pre>
 */
public final class HealthTransitions {

    public enum Outcome { OK, RECOVERED, FAILED, CIRCUIT_OPENED, STILL_OPEN }

    private HealthTransitions() {
    }

    public static Outcome onHealthSuccess(BackendServer server) {
        if (server.getStatus().isParked()) {
            server.setConsecutiveFailures(0);
            return Outcome.OK; // a passing check never un-pauses a server: only a wake does
        }
        boolean wasOpen = server.getStatus().isFailed();
        server.setConsecutiveFailures(0);
        if (wasOpen) {
            server.setStatus(ServerStatus.HEALTHY);
            return Outcome.RECOVERED;
        }
        return Outcome.OK;
    }

    public static Outcome onHealthFailure(BackendServer server, int failureThreshold) {
        int failures = server.getConsecutiveFailures() + 1;
        server.setConsecutiveFailures(failures);
        if (!server.getStatus().isRoutable()) {
            server.setAiScore(0.0);
            return Outcome.STILL_OPEN;
        }
        if (failures >= failureThreshold) {
            server.setStatus(ServerStatus.CIRCUIT_OPEN);
            server.setAiScore(0.0);
            return Outcome.CIRCUIT_OPENED;
        }
        server.setStatus(ServerStatus.DEGRADED);
        return Outcome.FAILED;
    }
}
