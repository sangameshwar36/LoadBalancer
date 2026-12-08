package com.smartlb.gateway.monitoring.dto;

import com.smartlb.gateway.monitoring.PollCycleResult;

/** Result of a manual poll: the cycle summary plus the pool state right after it. */
public record PollNowResponse(PollCycleResult cycle, WebsiteLatestMetricsResponse latest) {
}
