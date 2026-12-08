package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.domain.ServerMetricLog;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class MetricSmootherTest {

    private static final String URL = "http://127.0.0.1:9001";
    private final MetricSmoother smoother = new MetricSmoother(new PollerProperties(false, 5000, 100,
            Duration.ZERO, Duration.ofMillis(1500), Duration.ofMillis(2000), 3, 0.7, 5, Duration.ofHours(24),
            600_000, 4, 2));
    private final UUID id = UUID.randomUUID();

    private static SmoothedMetrics m(Double cpu, Double latency, Integer active) {
        return new SmoothedMetrics(cpu, 40.0, latency, active, 0.0, Instant.now());
    }

    @Test
    void firstSampleIsTakenAsIsThenBlended() {
        SmoothedMetrics first = smoother.update(id, URL, m(20.0, 100.0, 10), Optional::empty);
        assertThat(first.cpuUsage()).isEqualTo(20.0);

        SmoothedMetrics second = smoother.update(id, URL, m(80.0, 2000.0, 30), Optional::empty);
        assertThat(second.cpuUsage()).isCloseTo(0.7 * 80 + 0.3 * 20, within(1e-9));        // 62
        assertThat(second.responseTimeMs()).isCloseTo(0.7 * 2000 + 0.3 * 100, within(1e-9)); // 1430
        assertThat(second.activeConnections()).isEqualTo(24);                                   // 0.7*30+0.3*10
    }

    @Test
    void missingValueKeepsPrevious() {
        smoother.update(id, URL, m(20.0, 100.0, 10), Optional::empty);
        SmoothedMetrics next = smoother.update(id, URL, m(null, 200.0, null), Optional::empty);
        assertThat(next.cpuUsage()).isEqualTo(20.0);
        assertThat(next.activeConnections()).isEqualTo(10);
    }

    @Test
    void seedsFromPreviousLogWhenNoState() {
        ServerMetricLog prev = new ServerMetricLog();
        prev.setCpuUsage(80.0);
        prev.setResponseTimeMs(1000.0);
        SmoothedMetrics s = smoother.update(id, URL, m(50.0, 100.0, 1), () -> Optional.of(prev));
        assertThat(s.cpuUsage()).isCloseTo(0.7 * 50 + 0.3 * 80, within(1e-9));
        assertThat(s.responseTimeMs()).isCloseTo(0.7 * 100 + 0.3 * 1000, within(1e-9));
    }

    @Test
    void baseUrlChangeOrForgetStartsOver() {
        smoother.update(id, URL, m(20.0, 100.0, 1), Optional::empty);
        assertThat(smoother.get(id, "http://other:1")).isEmpty();
        assertThat(smoother.update(id, "http://other:1", m(90.0, 100.0, 1), Optional::empty).cpuUsage())
                .isEqualTo(90.0);

        smoother.forget(id);
        assertThat(smoother.get(id, "http://other:1")).isEmpty();
    }

    @Test
    void retainOnlyDropsUnknownServers() {
        UUID other = UUID.randomUUID();
        smoother.update(id, URL, m(1.0, 1.0, 1), Optional::empty);
        smoother.update(other, URL, m(1.0, 1.0, 1), Optional::empty);
        smoother.retainOnly(List.of(other));
        assertThat(smoother.get(id, URL)).isEmpty();
        assertThat(smoother.get(other, URL)).isPresent();
    }
}
