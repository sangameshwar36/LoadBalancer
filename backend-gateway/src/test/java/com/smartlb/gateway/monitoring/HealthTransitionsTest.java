package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.ServerStatus;
import org.junit.jupiter.api.Test;

import static com.smartlb.gateway.monitoring.HealthTransitions.Outcome.CIRCUIT_OPENED;
import static com.smartlb.gateway.monitoring.HealthTransitions.Outcome.FAILED;
import static com.smartlb.gateway.monitoring.HealthTransitions.Outcome.OK;
import static com.smartlb.gateway.monitoring.HealthTransitions.Outcome.RECOVERED;
import static com.smartlb.gateway.monitoring.HealthTransitions.Outcome.STILL_OPEN;
import static org.assertj.core.api.Assertions.assertThat;

class HealthTransitionsTest {

    private final BackendServer server = new BackendServer("S", "http://127.0.0.1:9001");

    @Test
    void opensCircuitOnThirdConsecutiveFailure() {
        server.setAiScore(70.0);
        assertThat(HealthTransitions.onHealthFailure(server, 3)).isEqualTo(FAILED);
        assertThat(server.getStatus()).isEqualTo(ServerStatus.DEGRADED);
        assertThat(server.getAiScore()).isEqualTo(70.0);

        assertThat(HealthTransitions.onHealthFailure(server, 3)).isEqualTo(FAILED);
        assertThat(server.getConsecutiveFailures()).isEqualTo(2);

        assertThat(HealthTransitions.onHealthFailure(server, 3)).isEqualTo(CIRCUIT_OPENED);
        assertThat(server.getStatus()).isEqualTo(ServerStatus.CIRCUIT_OPEN);
        assertThat(server.getAiScore()).isZero();

        assertThat(HealthTransitions.onHealthFailure(server, 3)).isEqualTo(STILL_OPEN);
        assertThat(server.getConsecutiveFailures()).isEqualTo(4);
    }

    @Test
    void successResetsFailuresWithoutOpening() {
        HealthTransitions.onHealthFailure(server, 3);
        HealthTransitions.onHealthFailure(server, 3);
        assertThat(HealthTransitions.onHealthSuccess(server)).isEqualTo(OK);
        assertThat(server.getConsecutiveFailures()).isZero();
        // Third failure after a success is only the first of a new streak.
        assertThat(HealthTransitions.onHealthFailure(server, 3)).isEqualTo(FAILED);
    }

    @Test
    void recoveryProbeClosesCircuit() {
        server.setStatus(ServerStatus.CIRCUIT_OPEN);
        server.setConsecutiveFailures(9);
        assertThat(HealthTransitions.onHealthSuccess(server)).isEqualTo(RECOVERED);
        assertThat(server.getStatus()).isEqualTo(ServerStatus.HEALTHY);
        assertThat(server.getConsecutiveFailures()).isZero();
    }

    @Test
    void downServerAlsoRecovers() {
        server.setStatus(ServerStatus.DOWN);
        assertThat(HealthTransitions.onHealthSuccess(server)).isEqualTo(RECOVERED);
        assertThat(server.getStatus()).isEqualTo(ServerStatus.HEALTHY);
    }

    @Test
    void parkedServersAreNeverMovedByHealthResults() {
        for (ServerStatus parked : new ServerStatus[]{ServerStatus.PAUSED, ServerStatus.DRAINING}) {
            server.setStatus(parked);
            server.setAiScore(0.0);
            assertThat(HealthTransitions.onHealthSuccess(server)).isEqualTo(OK);
            assertThat(server.getStatus()).isEqualTo(parked); // only a wake un-pauses
            assertThat(HealthTransitions.onHealthFailure(server, 3)).isEqualTo(STILL_OPEN);
            assertThat(server.getStatus()).isEqualTo(parked);
            assertThat(server.getAiScore()).isZero();
        }
    }
}
