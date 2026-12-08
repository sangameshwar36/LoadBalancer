package com.smartlb.gateway.monitoring;

/** What started a poll + rescore cycle. */
public enum PollTrigger {
    /** The fixed-delay timer (every {@code smartlb.poller.interval-ms}). */
    SCHEDULED,
    /** {@code smartlb.poller.request-threshold} requests were routed to the website. */
    REQUEST_THRESHOLD,
    /** {@code POST /api/websites/{id}/poll-now}. */
    MANUAL
}
