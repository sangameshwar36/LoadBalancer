package com.smartlb.gateway.autoscaling.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.smartlb.gateway.domain.ScalingEventLog;
import com.smartlb.gateway.domain.ServerStatus;

import java.time.Instant;
import java.util.UUID;

/** One entry of {@code GET /api/websites/{id}/scaling-events}, newest first. Saturations are fractions 0-1. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ScalingEventResponse(
        Long id,
        Instant timestamp,
        ScalingEventLog.Action action,
        ScalingEventLog.Trigger trigger,
        UUID serverId,
        String serverName,
        ServerStatus resultingStatus,
        Double currentSaturation,
        Double predictedSaturation,
        Double predictedRps,
        Double confidence,
        String reason,
        String explanation,
        String modelVersion) {

    public static ScalingEventResponse from(ScalingEventLog l) {
        return new ScalingEventResponse(l.getId(), l.getTimestamp(), l.getAction(), l.getTrigger(), l.getServerId(),
                l.getServerName(), l.getResultingStatus(), l.getCurrentSaturation(), l.getPredictedSaturation(),
                l.getPredictedRps(), l.getConfidence(), l.getReason(), l.getExplanation(), l.getModelVersion());
    }
}
