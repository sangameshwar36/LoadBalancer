package com.smartlb.gateway.monitoring.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.smartlb.gateway.domain.ServerMetricLog;
import com.smartlb.gateway.monitoring.SmoothedMetrics;

import java.time.Instant;

/** One metric sample; null fields mean "not reported". */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record MetricValues(
        Double cpuUsage,
        Double memoryUsage,
        Double responseTimeMs,
        Integer activeConnections,
        Double errorRate,
        Instant recordedAt) {

    public static MetricValues from(SmoothedMetrics m) {
        return new MetricValues(round(m.cpuUsage()), round(m.memoryUsage()), round(m.responseTimeMs()),
                m.activeConnections(), round4(m.errorRate()), m.recordedAt());
    }

    public static MetricValues from(ServerMetricLog l) {
        return new MetricValues(l.getCpuUsage(), l.getMemoryUsage(), l.getResponseTimeMs(),
                l.getActiveConnections(), l.getErrorRate(), l.getRecordedAt());
    }

    private static Double round(Double v) {
        return v == null ? null : Math.round(v * 100.0) / 100.0;
    }

    private static Double round4(Double v) {
        return v == null ? null : Math.round(v * 10_000.0) / 10_000.0;
    }
}
