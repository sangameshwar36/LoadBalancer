package com.smartlb.gateway.ratelimit;

import com.smartlb.gateway.proxy.ProxyProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimiterServiceTest {

    private final RateLimiterService limiter =
            new RateLimiterService(new RateLimitProperties(List.of(), 1000, Duration.ofMinutes(10)));
    private final UUID site = UUID.randomUUID();

    private static RateLimitPolicy policy(Integer rps, Integer burst, Integer clientRps, Integer clientBurst) {
        return new RateLimitPolicy(RateLimitPolicy.Limit.of(rps, burst), RateLimitPolicy.Limit.of(clientRps, clientBurst));
    }

    @Test
    void noPolicyMeansNoDecision() {
        assertThat(limiter.tryAcquire(site, RateLimitPolicy.NONE, "1.1.1.1")).isNull();
        assertThat(RateLimitPolicy.Limit.of(0, 10)).isNull();
        assertThat(RateLimitPolicy.Limit.of(5, null)).isEqualTo(new RateLimitPolicy.Limit(5, 5));
    }

    @Test
    void burstThenRefusedWithRetryAfter() {
        RateLimitPolicy p = policy(1, 3, null, null);
        for (int remaining = 2; remaining >= 0; remaining--) {
            RateLimiterService.Decision d = limiter.tryAcquire(site, p, "a");
            assertThat(d.allowed()).isTrue();
            assertThat(d.remaining()).isEqualTo(remaining);
            assertThat(d.limit()).isEqualTo(3);
        }
        RateLimiterService.Decision d = limiter.tryAcquire(site, p, "a");
        assertThat(d.allowed()).isFalse();
        assertThat(d.scope()).isEqualTo(RateLimiterService.Scope.WEBSITE);
        assertThat(d.retryAfterSeconds()).isEqualTo(1);
        assertThat(d.resetSeconds()).isBetween(2L, 3L);
    }

    @Test
    void clientOverItsLimitDoesNotSpendWebsiteTokens() {
        RateLimitPolicy p = policy(1, 3, 1, 1);
        assertThat(limiter.tryAcquire(site, p, "abuser").allowed()).isTrue();
        for (int i = 0; i < 10; i++) {
            RateLimiterService.Decision d = limiter.tryAcquire(site, p, "abuser");
            assertThat(d.allowed()).isFalse();
            assertThat(d.scope()).isEqualTo(RateLimiterService.Scope.CLIENT);
        }
        // website bucket still has 2 of 3 tokens for everyone else
        assertThat(limiter.tryAcquire(site, p, "b").allowed()).isTrue();
        assertThat(limiter.tryAcquire(site, p, "c").allowed()).isTrue();
        assertThat(limiter.tryAcquire(site, p, "d").scope()).isEqualTo(RateLimiterService.Scope.WEBSITE);
    }

    @Test
    void websiteRefusalGivesTheClientItsTokenBack() {
        RateLimitPolicy p = policy(1, 1, 1, 2);
        assertThat(limiter.tryAcquire(site, p, "x").allowed()).isTrue();  // client 1 left, site 0
        assertThat(limiter.tryAcquire(site, p, "x").scope()).isEqualTo(RateLimiterService.Scope.WEBSITE);
        // client token refunded: the client still has 1, so its next refusal is again the website's
        assertThat(limiter.tryAcquire(site, p, "x").scope()).isEqualTo(RateLimiterService.Scope.WEBSITE);
    }

    @Test
    void reportsTheTighterBucketWhenAllowed() {
        RateLimiterService.Decision d = limiter.tryAcquire(site, policy(100, 100, 1, 2), "x");
        assertThat(d.scope()).isEqualTo(RateLimiterService.Scope.CLIENT);
        assertThat(d.limit()).isEqualTo(2);
        assertThat(d.remaining()).isEqualTo(1);
    }

    @Test
    void changedLimitStartsAFreshBucketAndForgetDropsBuckets() {
        limiter.tryAcquire(site, policy(1, 1, 1, 1), "x");
        assertThat(limiter.tryAcquire(site, policy(1, 1, 1, 1), "x").allowed()).isFalse();
        assertThat(limiter.tryAcquire(site, policy(2, 2, 2, 2), "x").allowed()).isTrue();
        assertThat(limiter.trackedClients()).isEqualTo(2);
        limiter.forget(site);
        assertThat(limiter.trackedClients()).isZero();
    }

    @Test
    void retryStatusesNeverContain429() {
        ProxyProperties props = new ProxyProperties(Duration.ofSeconds(1), Duration.ofSeconds(1), 1024,
                Set.of(429, 502, 503, 504));
        assertThat(props.retryStatuses()).containsExactlyInAnyOrder(502, 503, 504);
    }
}
