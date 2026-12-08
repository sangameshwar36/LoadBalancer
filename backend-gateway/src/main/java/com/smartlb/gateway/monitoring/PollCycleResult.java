package com.smartlb.gateway.monitoring;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.smartlb.gateway.monitoring.scoring.ScoringOutcome;

import java.time.Instant;
import java.util.UUID;

/** Summary of one poll + rescore cycle of a website. {@code scoringSource} is null if the pool was empty. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PollCycleResult(
        UUID websiteId,
        PollTrigger trigger,
        Instant startedAt,
        long durationMs,
        int serversPolled,
        int healthy,
        int degraded,
        int unavailable,
        ScoringOutcome.Source scoringSource,
        String modelVersion) {
}
