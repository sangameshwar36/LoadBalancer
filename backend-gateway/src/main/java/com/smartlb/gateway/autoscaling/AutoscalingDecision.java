package com.smartlb.gateway.autoscaling;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The latest autoscaling evaluation of a website (kept in memory, HOLDs included) and what the gateway did with it.
 *
 * @param source  {@code ML_ENGINE}, or {@code FALLBACK} (policy bounds + scheduled events only) when ml-engine is down
 * @param outcome {@code APPLIED}, {@code NO_ACTION} (HOLD), {@code COOLDOWN}, {@code SETTLING} (a scale-up just
 *                happened), {@code REJECTED} (target no longer valid) or {@code FAILED}
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AutoscalingDecision(
        Instant evaluatedAt,
        String source,
        String modelVersion,
        String action,
        String reason,
        String explanation,
        Double currentSaturation,
        Double predictedSaturation,
        Double currentRps,
        Double predictedRps,
        Double confidence,
        Integer activeServers,
        Integer desiredActiveServers,
        Double latencyElasticity,
        Double kneeSaturation,
        Double comfortSaturation,
        String activeEvent,
        List<UUID> targetServerIds,
        List<String> targetServerNames,
        String outcome,
        List<ServerSaturation> servers) {

    public record ServerSaturation(UUID serverId, String serverName, String status, Double saturation) {
    }

    public AutoscalingDecision withOutcome(String newOutcome, List<String> names) {
        return new AutoscalingDecision(evaluatedAt, source, modelVersion, action, reason, explanation,
                currentSaturation, predictedSaturation, currentRps, predictedRps, confidence, activeServers,
                desiredActiveServers, latencyElasticity, kneeSaturation, comfortSaturation, activeEvent,
                targetServerIds, names, newOutcome, servers);
    }
}
