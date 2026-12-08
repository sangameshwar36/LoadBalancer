package com.smartlb.gateway.autoscaling;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Settings of the autoscaling coordinator ({@code smartlb.autoscaling.*}). Per-website policy (on/off, min/max
 * active servers, cooldown) lives on {@code Website}.
 *
 * @param historySamples  raw samples per active server sent to {@code /predict-scale}
 * @param rpsSamples      request-rate samples (one per poll interval) sent to {@code /predict-scale}
 * @param lookahead       forecast horizon of the Holt forecaster
 * @param baselineWindow  window for each server's lowest observed latency (its unloaded service time)
 * @param drainTimeout    longest a DRAINING server waits for in-flight requests before it is paused
 * @param lifecycleTimeout timeout of the best-effort {@code /lifecycle/pause|resume} calls and the wake health check
 * @param scaleUpSettle   minimum gap between two autoscaler scale-ups, so new capacity shows up in the metrics
 * @param logRetention    scaling decision logs older than this are pruned
 */
@Validated
@ConfigurationProperties(prefix = "smartlb.autoscaling")
public record AutoscalingProperties(
        @Min(1) int historySamples,
        @Min(2) int rpsSamples,
        @NotNull Duration lookahead,
        @NotNull Duration baselineWindow,
        @NotNull Duration drainTimeout,
        @NotNull Duration lifecycleTimeout,
        @NotNull Duration scaleUpSettle,
        @NotNull Duration logRetention) {
}
