package com.smartlb.gateway.autoscaling.dto;

import com.smartlb.gateway.domain.TrafficEvent;

import java.time.Instant;
import java.util.UUID;

/** A scheduled traffic window; {@code phase} is computed at response time. */
public record TrafficEventResponse(
        UUID id,
        UUID websiteId,
        String eventName,
        Instant startTime,
        Instant endTime,
        int preWarmMinutes,
        int targetMinServers,
        double expectedTrafficMultiplier,
        TrafficEvent.Phase phase,
        Instant createdAt) {

    public static TrafficEventResponse from(TrafficEvent e, UUID websiteId, Instant now) {
        return new TrafficEventResponse(e.getId(), websiteId, e.getEventName(), e.getStartTime(), e.getEndTime(),
                e.getPreWarmMinutes(), e.getTargetMinServers(), e.getExpectedTrafficMultiplier(), e.phaseAt(now),
                e.getCreatedAt());
    }
}
