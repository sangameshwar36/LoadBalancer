package com.smartlb.gateway.monitoring.scoring;

import com.smartlb.gateway.contract.ScoreRequest;
import com.smartlb.gateway.domain.ServerStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class LocalFallbackScorerTest {

    private final LocalFallbackScorer scorer = new LocalFallbackScorer();

    private static ScoreRequest.ServerSnapshot snap(String status, int failures, Double cpu, Double latency,
                                                    Double errors) {
        ScoreRequest.Metrics m = cpu == null && latency == null ? null
                : new ScoreRequest.Metrics(cpu, 40.0, latency, 5, errors, null);
        return new ScoreRequest.ServerSnapshot(UUID.randomUUID(), "s", status, failures, 60.0, m, List.of());
    }

    @Test
    void ordersByCpuLatencyAndErrors() {
        double good = scorer.score(snap("HEALTHY", 0, 20.0, 50.0, 0.0)).score();
        double busy = scorer.score(snap("HEALTHY", 0, 70.0, 50.0, 0.0)).score();
        double slow = scorer.score(snap("HEALTHY", 0, 20.0, 2000.0, 0.0)).score();
        double failing = scorer.score(snap("HEALTHY", 0, 20.0, 50.0, 0.5)).score();
        assertThat(good).isGreaterThan(busy).isGreaterThan(0);
        assertThat(good).isGreaterThan(slow);
        assertThat(good).isGreaterThan(failing);
    }

    @Test
    void overloadIsPenalizedSteeply() {
        double at80 = scorer.score(snap("HEALTHY", 0, 80.0, 50.0, 0.0)).score();
        double at95 = scorer.score(snap("HEALTHY", 0, 95.0, 50.0, 0.0)).score();
        assertThat(at95).isLessThan(at80 / 5);
        assertThat(scorer.score(snap("HEALTHY", 0, 95.0, 50.0, 0.0)).recommendedStatus())
                .isEqualTo(ServerStatus.DEGRADED);
    }

    @Test
    void unroutableServersScoreZero() {
        assertThat(scorer.score(snap("CIRCUIT_OPEN", 3, 1.0, 1.0, 0.0)).score()).isZero();
        assertThat(scorer.score(snap("DOWN", 0, 1.0, 1.0, 0.0)).score()).isZero();
    }

    @Test
    void noMetricsKeepsCurrentScoreAndIsDeterministic() {
        assertThat(scorer.score(snap("HEALTHY", 0, null, null, null)).score()).isEqualTo(60.0);
        ScoreRequest.ServerSnapshot s = snap("HEALTHY", 0, 33.0, 123.0, 0.01);
        assertThat(scorer.score(s)).isEqualTo(scorer.score(s));
    }
}
