package com.smartlb.gateway.proxy;

import com.smartlb.gateway.domain.RoutingStrategy;
import com.smartlb.gateway.domain.ServerStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ProxyRoutingServiceTest {

    @Test
    void normalizesHostHeader() {
        assertThat(ProxyRoutingService.normalizeHostHeader("Sample-CLG.local:8080")).isEqualTo("sample-clg.local");
        assertThat(ProxyRoutingService.normalizeHostHeader("sample-clg.local.")).isEqualTo("sample-clg.local");
        assertThat(ProxyRoutingService.normalizeHostHeader("[::1]:8080")).isEqualTo("[::1]");
        assertThat(ProxyRoutingService.normalizeHostHeader(null)).isEmpty();
    }

    @Test
    void weightedPickNeverChoosesZeroWeightWhenOthersArePositive() {
        RouteTarget zero = target("a", 0);
        RouteTarget one = target("b", 1);
        for (int i = 0; i < 1000; i++) {
            assertThat(ProxyRoutingService.weightedPick(List.of(zero, one))).isSameAs(one);
        }
    }

    @Test
    void retryPrefersHighestRemainingScoreOrNextInRotation() {
        RouteTarget a = target("a", 90);
        RouteTarget b = target("b", 10);
        RouteTarget c = target("c", 50);
        var service = new ProxyRoutingService(null, null, null, new NoTx());
        var ai = new ResolvedRoute(UUID.randomUUID(), "w", RoutingStrategy.AI_WEIGHTED, List.of(a, b, c));
        assertThat(service.selectRetry(ai, a)).contains(c);
        var rr = new ResolvedRoute(UUID.randomUUID(), "w", RoutingStrategy.ROUND_ROBIN, List.of(a, b, c));
        assertThat(service.selectRetry(rr, a)).contains(b);
        assertThat(service.selectRetry(rr, c)).contains(a);
        var single = new ResolvedRoute(UUID.randomUUID(), "w", RoutingStrategy.AI_WEIGHTED, List.of(a));
        assertThat(service.selectRetry(single, a)).isEmpty();
    }

    @Test
    void formatsScore() {
        assertThat(ReverseProxyFilter.formatScore(80.0)).isEqualTo("80.0");
        assertThat(ReverseProxyFilter.formatScore(72.456)).isEqualTo("72.46");
    }

    private static RouteTarget target(String name, double score) {
        return new RouteTarget(UUID.randomUUID(), name, "http://" + name, ServerStatus.HEALTHY, score);
    }

    /** Selection never touches the database. */
    private static final class NoTx extends org.springframework.transaction.support.AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {
        }
    }
}
