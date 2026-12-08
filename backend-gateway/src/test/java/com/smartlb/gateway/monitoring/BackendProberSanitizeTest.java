package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.contract.BackendMetricsPayload;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class BackendProberSanitizeTest {

    private final Instant now = Instant.parse("2026-12-08T10:00:00Z");

    @Test
    void clampsOutOfRangeValues() {
        SmoothedMetrics s = BackendProber.sanitize(
                new BackendMetricsPayload(150.0, -5.0, -1.0, -3, 2.0, now), now);
        assertThat(s.cpuUsage()).isEqualTo(100.0);
        assertThat(s.memoryUsage()).isEqualTo(0.0);
        assertThat(s.responseTimeMs()).isEqualTo(0.0);
        assertThat(s.activeConnections()).isZero();
        assertThat(s.errorRate()).isEqualTo(1.0);
    }

    @Test
    void dropsNonFiniteValuesAndKeepsNullsUnknown() {
        SmoothedMetrics s = BackendProber.sanitize(
                new BackendMetricsPayload(Double.NaN, Double.POSITIVE_INFINITY, null, null, null, null), now);
        assertThat(s.cpuUsage()).isNull();
        assertThat(s.memoryUsage()).isNull();
        assertThat(s.responseTimeMs()).isNull();
        assertThat(s.recordedAt()).isEqualTo(now);
    }

    @Test
    void usesBackendTimestampOnlyWhenClocksAgree() {
        Instant close = now.minusSeconds(10);
        assertThat(BackendProber.sanitize(new BackendMetricsPayload(1.0, 1.0, 1.0, 1, 0.0, close), now)
                .recordedAt()).isEqualTo(close);
        assertThat(BackendProber.sanitize(new BackendMetricsPayload(1.0, 1.0, 1.0, 1, 0.0,
                now.minusSeconds(3600)), now).recordedAt()).isEqualTo(now);
    }
}
