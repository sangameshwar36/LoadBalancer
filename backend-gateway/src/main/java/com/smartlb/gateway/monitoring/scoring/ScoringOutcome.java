package com.smartlb.gateway.monitoring.scoring;

import com.smartlb.gateway.domain.ServerStatus;

import java.util.Map;
import java.util.UUID;

/** Scores for one website cycle, from ml-engine or the local fallback. */
public record ScoringOutcome(Source source, String modelVersion, Map<UUID, ServerResult> scores) {

    public enum Source { ML_ENGINE, FALLBACK }

    public record ServerResult(double score, ServerStatus recommendedStatus, String reason) {
    }
}
