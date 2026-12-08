package com.smartlb.gateway.autoscaling;

import com.smartlb.gateway.domain.ScalingEventLog;

/** Why a server is being paused or woken: copied into its {@link ScalingEventLog} row. */
public record ScalingContext(
        ScalingEventLog.Trigger trigger,
        String reason,
        String explanation,
        Double currentSaturation,
        Double predictedSaturation,
        Double predictedRps,
        Double confidence,
        String modelVersion) {

    public static ScalingContext manual(String reason, String explanation) {
        return new ScalingContext(ScalingEventLog.Trigger.MANUAL, reason, explanation, null, null, null, null, null);
    }
}
