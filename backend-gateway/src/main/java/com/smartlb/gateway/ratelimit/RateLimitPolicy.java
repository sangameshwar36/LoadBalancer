package com.smartlb.gateway.ratelimit;

import com.smartlb.gateway.domain.Website;

/**
 * A website's rate limits, snapshotted with its route. Either limit may be {@code null} (off).
 *
 * @param global    all of the website's traffic together
 * @param perClient each client IP (IPv6: each /64) separately
 */
public record RateLimitPolicy(Limit global, Limit perClient) {

    public static final RateLimitPolicy NONE = new RateLimitPolicy(null, null);

    /**
     * Token bucket: holds up to {@code burstCapacity} tokens, refilled continuously at {@code requestsPerSecond};
     * each request takes one.
     */
    public record Limit(int requestsPerSecond, int burstCapacity) {

        /** @return null (no limit) unless {@code requestsPerSecond > 0}; burst defaults to the rate */
        public static Limit of(Integer requestsPerSecond, Integer burstCapacity) {
            if (requestsPerSecond == null || requestsPerSecond <= 0) {
                return null;
            }
            int burst = burstCapacity == null || burstCapacity <= 0 ? requestsPerSecond : burstCapacity;
            return new Limit(requestsPerSecond, Math.max(burst, requestsPerSecond));
        }
    }

    public static RateLimitPolicy from(Website w) {
        Limit global = Limit.of(w.getRequestsPerSecond(), w.getBurstCapacity());
        Limit perClient = Limit.of(w.getPerClientRequestsPerSecond(), w.getPerClientBurstCapacity());
        return global == null && perClient == null ? NONE : new RateLimitPolicy(global, perClient);
    }

    public boolean isEmpty() {
        return global == null && perClient == null;
    }
}
