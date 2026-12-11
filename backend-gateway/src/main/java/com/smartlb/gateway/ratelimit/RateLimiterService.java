package com.smartlb.gateway.ratelimit;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * In-memory Bucket4j token buckets for the reverse proxy: one per website ({@link RateLimitPolicy#global()}) and one
 * per website and client ({@link RateLimitPolicy#perClient()}). Buckets are per gateway instance: with N gateway
 * replicas each enforces the limits on its own share of the traffic.
 * <p>
 * A request is checked against the client bucket first and then the website bucket, so a client that is already over
 * its own limit never spends the website's shared tokens; if the website bucket then refuses, the client's token is
 * given back. Changing a website's limits takes effect on its next request (new buckets, starting full).
 */
@Service
public class RateLimiterService {

    private static final Duration SECOND = Duration.ofSeconds(1);

    private final Map<UUID, Keyed> websites = new ConcurrentHashMap<>();
    private final Cache<ClientKey, Bucket> clients;

    public RateLimiterService(RateLimitProperties props) {
        this.clients = Caffeine.newBuilder()
                .maximumSize(props.maxTrackedClients())
                .expireAfterAccess(props.clientIdleTimeout().toNanos(), TimeUnit.NANOSECONDS)
                .build();
    }

    public enum Scope { WEBSITE, CLIENT }

    /**
     * Outcome for one request, with the values for the {@code X-RateLimit-*} headers. When allowed, they describe
     * whichever bucket has fewer tokens left; when refused, the bucket that refused.
     *
     * @param limit             burst capacity of that bucket ({@code X-RateLimit-Limit})
     * @param remaining         tokens left in it ({@code X-RateLimit-Remaining})
     * @param resetSeconds      seconds until it is full again ({@code X-RateLimit-Reset})
     * @param retryAfterSeconds when refused: seconds until one token is available ({@code Retry-After}), at least 1
     */
    public record Decision(boolean allowed, Scope scope, long limit, long remaining, long resetSeconds,
                           long retryAfterSeconds) {
    }

    /** Website bucket together with the limit it was built for, so a changed limit gets a new bucket. */
    private record Keyed(RateLimitPolicy.Limit limit, Bucket bucket) {
    }

    private record ClientKey(UUID websiteId, String client, RateLimitPolicy.Limit limit) {
    }

    /**
     * Takes one token for this request.
     *
     * @return null when the website has no rate limit (no headers, nothing counted)
     */
    public Decision tryAcquire(UUID websiteId, RateLimitPolicy policy, String clientKey) {
        if (policy == null || policy.isEmpty()) {
            websites.remove(websiteId);
            return null;
        }
        Bucket clientBucket = policy.perClient() == null ? null
                : clients.get(new ClientKey(websiteId, clientKey, policy.perClient()), k -> bucket(k.limit()));
        Bucket siteBucket = policy.global() == null ? null : websiteBucket(websiteId, policy.global());
        if (siteBucket == null) {
            websites.remove(websiteId);
        }

        ConsumptionProbe clientProbe = null;
        if (clientBucket != null) {
            clientProbe = clientBucket.tryConsumeAndReturnRemaining(1);
            if (!clientProbe.isConsumed()) {
                return refused(Scope.CLIENT, policy.perClient(), clientProbe);
            }
        }
        ConsumptionProbe siteProbe = null;
        if (siteBucket != null) {
            siteProbe = siteBucket.tryConsumeAndReturnRemaining(1);
            if (!siteProbe.isConsumed()) {
                if (clientBucket != null) {
                    clientBucket.addTokens(1); // this request never ran: the client keeps its token
                }
                return refused(Scope.WEBSITE, policy.global(), siteProbe);
            }
        }

        boolean useClient = siteProbe == null
                || (clientProbe != null && clientProbe.getRemainingTokens() < siteProbe.getRemainingTokens());
        return useClient
                ? allowed(Scope.CLIENT, policy.perClient(), clientProbe)
                : allowed(Scope.WEBSITE, policy.global(), siteProbe);
    }

    /** Drops a website's buckets (website deleted). */
    public void forget(UUID websiteId) {
        websites.remove(websiteId);
        clients.asMap().keySet().removeIf(k -> k.websiteId().equals(websiteId));
    }

    long trackedClients() {
        clients.cleanUp();
        return clients.estimatedSize();
    }

    private Bucket websiteBucket(UUID websiteId, RateLimitPolicy.Limit limit) {
        return websites.compute(websiteId, (id, cur) ->
                cur != null && cur.limit().equals(limit) ? cur : new Keyed(limit, bucket(limit))).bucket();
    }

    private static Bucket bucket(RateLimitPolicy.Limit limit) {
        return Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(limit.burstCapacity())
                        .refillGreedy(limit.requestsPerSecond(), SECOND)
                        .build())
                .build();
    }

    private static Decision allowed(Scope scope, RateLimitPolicy.Limit limit, ConsumptionProbe p) {
        return new Decision(true, scope, limit.burstCapacity(), p.getRemainingTokens(),
                ceilSeconds(p.getNanosToWaitForReset()), 0);
    }

    private static Decision refused(Scope scope, RateLimitPolicy.Limit limit, ConsumptionProbe p) {
        return new Decision(false, scope, limit.burstCapacity(), 0, ceilSeconds(p.getNanosToWaitForReset()),
                Math.max(1, ceilSeconds(p.getNanosToWaitForRefill())));
    }

    private static long ceilSeconds(long nanos) {
        return nanos <= 0 ? 0 : (nanos + 999_999_999L) / 1_000_000_000L;
    }
}
