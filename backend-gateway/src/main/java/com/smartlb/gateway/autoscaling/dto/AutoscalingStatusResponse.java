package com.smartlb.gateway.autoscaling.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.smartlb.gateway.autoscaling.AutoscalingDecision;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * {@code GET /api/websites/{id}/autoscaling}: policy, pool counts and the latest decision (HOLDs included; null
 * until the first evaluation, or while autoscaling is off). {@code rpsHistory} is one sample per poll interval.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AutoscalingStatusResponse(
        UUID websiteId,
        boolean autoscalingEnabled,
        int minActiveServers,
        int maxActiveServers,
        int cooldownSeconds,
        int activeServers,
        int drainingServers,
        int pausedServers,
        int unavailableServers,
        Instant lastActionAt,
        long cooldownRemainingSeconds,
        List<Double> rpsHistory,
        AutoscalingDecision lastDecision) {
}
