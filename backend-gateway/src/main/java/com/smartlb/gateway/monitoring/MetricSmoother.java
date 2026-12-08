package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.domain.ServerMetricLog;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Exponential moving average per backend server: {@code smoothed = alpha * new + (1 - alpha) * previous}.
 * <p>
 * State lives in memory (thread-safe). The first sample after a restart is blended with the previous
 * {@link ServerMetricLog} of that server, so smoothing continues across restarts. State is keyed by server id
 * and base URL: if the URL changes, or the server recovers from an open circuit, smoothing starts over.
 */
@Component
public class MetricSmoother {

    private record State(String baseUrl, SmoothedMetrics metrics) {
    }

    private final double alpha;
    private final Map<UUID, State> state = new ConcurrentHashMap<>();

    public MetricSmoother(PollerProperties props) {
        this.alpha = props.emaAlpha();
    }

    /**
     * @param previousLog supplies the last persisted raw sample; only called when there is no in-memory state
     */
    public SmoothedMetrics update(UUID serverId, String baseUrl, SmoothedMetrics raw,
                                  Supplier<Optional<ServerMetricLog>> previousLog) {
        State current = state.get(serverId);
        SmoothedMetrics prev;
        if (current != null && current.baseUrl().equals(baseUrl)) {
            prev = current.metrics();
        } else {
            prev = previousLog.get().map(MetricSmoother::fromLog).orElse(null);
        }
        SmoothedMetrics next = prev == null ? raw : blend(prev, raw);
        state.put(serverId, new State(baseUrl, next));
        return next;
    }

    public Optional<SmoothedMetrics> get(UUID serverId, String baseUrl) {
        State s = state.get(serverId);
        return s != null && s.baseUrl().equals(baseUrl) ? Optional.of(s.metrics()) : Optional.empty();
    }

    public void forget(UUID serverId) {
        state.remove(serverId);
    }

    /** Drops state of servers that no longer exist / are no longer polled. */
    public void retainOnly(Collection<UUID> serverIds) {
        state.keySet().retainAll(serverIds);
    }

    SmoothedMetrics blend(SmoothedMetrics prev, SmoothedMetrics raw) {
        Double active = ema(toDouble(raw.activeConnections()), toDouble(prev.activeConnections()));
        return new SmoothedMetrics(
                ema(raw.cpuUsage(), prev.cpuUsage()),
                ema(raw.memoryUsage(), prev.memoryUsage()),
                ema(raw.responseTimeMs(), prev.responseTimeMs()),
                active == null ? null : (int) Math.round(active),
                ema(raw.errorRate(), prev.errorRate()),
                raw.recordedAt());
    }

    /** A missing new value keeps the previous one; a missing previous value takes the new one. */
    private Double ema(Double next, Double prev) {
        if (next == null) {
            return prev;
        }
        if (prev == null) {
            return next;
        }
        return alpha * next + (1 - alpha) * prev;
    }

    private static Double toDouble(Integer v) {
        return v == null ? null : v.doubleValue();
    }

    public static SmoothedMetrics fromLog(ServerMetricLog log) {
        return new SmoothedMetrics(log.getCpuUsage(), log.getMemoryUsage(), log.getResponseTimeMs(),
                log.getActiveConnections(), log.getErrorRate(), log.getRecordedAt());
    }
}
