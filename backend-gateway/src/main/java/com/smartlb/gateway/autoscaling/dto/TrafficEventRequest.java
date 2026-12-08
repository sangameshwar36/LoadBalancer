package com.smartlb.gateway.autoscaling.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;

/**
 * {@code POST /api/websites/{id}/traffic-events}. Times are ISO-8601 instants; {@code endTime} must be after
 * {@code startTime} and in the future. Defaults: 15 min pre-warm, 1 target server, x1.0 traffic.
 */
public record TrafficEventRequest(
        @NotBlank @Size(max = 200) String eventName,
        @NotNull Instant startTime,
        @NotNull Instant endTime,
        @Min(0) @Max(10080) Integer preWarmMinutes,
        @Min(1) @Max(256) Integer targetMinServers,
        @DecimalMin("0.1") @DecimalMax("100.0") Double expectedTrafficMultiplier) {
}
