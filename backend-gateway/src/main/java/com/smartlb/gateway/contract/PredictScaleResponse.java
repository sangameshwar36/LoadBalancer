package com.smartlb.gateway.contract;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * CONTRACTS.md §7 — response of {@code POST /predict-scale}. Unlike the other contracts it is camelCase, the shape
 * the autoscaling spec asked for. Unknown fields are ignored.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PredictScaleResponse(
        String modelVersion,
        Instant evaluatedAt,
        String action,
        List<UUID> targetServerIds,
        Double currentSaturation,
        Double predictedSaturation,
        Double predictedRps,
        Double currentRps,
        Double confidence,
        String reason,
        String explanation,
        Integer activeServers,
        Integer pausedServers,
        Integer desiredActiveServers,
        Double latencyElasticity,
        Double kneeSaturation,
        Double comfortSaturation,
        String activeEvent,
        List<ServerSaturation> servers) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ServerSaturation(UUID serverId, String serverName, String status, Double saturation) {
    }
}
