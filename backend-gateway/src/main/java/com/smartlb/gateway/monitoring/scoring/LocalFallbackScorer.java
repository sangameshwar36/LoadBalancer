package com.smartlb.gateway.monitoring.scoring;

import com.smartlb.gateway.contract.ScoreRequest;
import com.smartlb.gateway.domain.ServerStatus;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Deterministic in-process scorer used when ml-engine is unreachable, so routing never breaks.
 * Deliberately simpler than ml-engine: CPU headroom, latency and error rate, plus the same steep
 * overload decay above 85 % CPU.
 */
@Component
public class LocalFallbackScorer {

    public static final String MODEL_VERSION = "gateway-fallback-1";

    public ScoringOutcome scoreAll(ScoreRequest request) {
        Map<UUID, ScoringOutcome.ServerResult> out = new LinkedHashMap<>();
        for (ScoreRequest.ServerSnapshot s : request.servers()) {
            out.put(s.serverId(), score(s));
        }
        return new ScoringOutcome(ScoringOutcome.Source.FALLBACK, MODEL_VERSION, out);
    }

    public ScoringOutcome.ServerResult score(ScoreRequest.ServerSnapshot s) {
        ServerStatus status = ServerStatus.valueOf(s.status());
        if (!status.isRoutable()) {
            return new ScoringOutcome.ServerResult(0.0, status, "server is " + status);
        }
        ScoreRequest.Metrics m = s.metrics();
        if (m == null) {
            double kept = s.consecutiveFailures() > 0 ? s.currentScore() * 0.85 : s.currentScore();
            return result(kept, s, "fallback: no metrics, kept current score");
        }
        double cpu = m.cpuUsage() == null ? 50.0 : m.cpuUsage();
        double latency = m.responseTimeMs() == null ? 200.0 : m.responseTimeMs();
        double errors = m.errorRate() == null ? 0.0 : m.errorRate();

        double cpuScore = 1.0 - cpu / 100.0;
        double latencyScore = 1.0 / (1.0 + latency / 250.0);
        double errorScore = 1.0 - errors;
        double score = 100.0 * (0.40 * cpuScore + 0.35 * latencyScore + 0.25 * errorScore);
        if (cpu > 85.0) {
            score *= Math.exp(-0.3 * (cpu - 85.0));
        }
        score *= Math.pow(0.85, s.consecutiveFailures());
        return result(score, s, "fallback: cpu/latency/error heuristic");
    }

    private static ScoringOutcome.ServerResult result(double raw, ScoreRequest.ServerSnapshot s, String reason) {
        double score = Math.round(Math.max(0.0, Math.min(100.0, raw)) * 100.0) / 100.0;
        ServerStatus rec = score < 30.0 || s.consecutiveFailures() > 0 ? ServerStatus.DEGRADED : ServerStatus.HEALTHY;
        return new ScoringOutcome.ServerResult(score, rec, reason);
    }
}
