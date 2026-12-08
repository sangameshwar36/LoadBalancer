package com.smartlb.gateway.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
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

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void parsesAliasFieldNamesIntoAllFiveMetrics() throws Exception {
        String json = """
                {
                  "cpu_usage_percent": 42.5,
                  "memory_usage_percent": 63.0,
                  "avg_response_time_ms": 120.25,
                  "active_connections": 7,
                  "total_errors": 5,
                  "total_requests": 200,
                  "timestamp": "2026-12-08T09:59:50Z"
                }
                """;
        SmoothedMetrics s = BackendProber.sanitize(mapper.readValue(json, BackendMetricsPayload.class), now);
        assertThat(s.cpuUsage()).isEqualTo(42.5);
        assertThat(s.memoryUsage()).isEqualTo(63.0);
        assertThat(s.responseTimeMs()).isEqualTo(120.25);
        assertThat(s.activeConnections()).isEqualTo(7);
        assertThat(s.errorRate()).isEqualTo(0.025);
        assertThat(s.recordedAt()).isEqualTo(Instant.parse("2026-12-08T09:59:50Z"));
    }

    @Test
    void standardFieldNamesWinOverAliases() throws Exception {
        String json = """
                {"cpu_usage": 10.0, "cpu_usage_percent": 90.0,
                 "memory_usage": 20.0, "memory_usage_percent": 80.0,
                 "response_time_ms": 30.0, "avg_response_time_ms": 300.0,
                 "active_requests": 4, "active_connections": 40,
                 "error_rate": 0.01, "total_errors": 50, "total_requests": 100}
                """;
        BackendMetricsPayload p = mapper.readValue(json, BackendMetricsPayload.class);
        assertThat(p).isEqualTo(new BackendMetricsPayload(10.0, 20.0, 30.0, 4, 0.01, null));
    }

    @Test
    void errorRateDefaultsToZeroWithoutUsableTotals() throws Exception {
        assertThat(mapper.readValue("{\"total_errors\": 3, \"total_requests\": 0}", BackendMetricsPayload.class)
                .errorRate()).isEqualTo(0.0);
        assertThat(mapper.readValue("{\"total_errors\": 3}", BackendMetricsPayload.class)
                .errorRate()).isEqualTo(0.0);
        assertThat(mapper.readValue("{\"cpu_usage\": 1.0}", BackendMetricsPayload.class)
                .errorRate()).isEqualTo(0.0);
    }
}
