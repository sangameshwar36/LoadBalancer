package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.contract.BackendMetricsPayload;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.security.BackendUrlPolicy;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Probes one backend: {@code GET baseUrl + healthEndpoint} (any 2xx = healthy) and, only if healthy,
 * {@code GET baseUrl + metricsEndpoint} (CONTRACTS.md §1). Never throws; failures are returned as data.
 * Runs on poller threads and touches no database state.
 */
@Component
public class BackendProber {

    /** Detached view of a backend taken at the start of a cycle. */
    public record Target(UUID serverId, String serverName, String baseUrl, String healthEndpoint,
                         String metricsEndpoint, ServerStatus status) {
    }

    public record ProbeResult(Target target, Instant checkedAt, boolean healthy, String healthError,
                              SmoothedMetrics metrics, String metricsError) {
    }

    private final RestClient healthClient;
    private final RestClient metricsClient;
    private final BackendUrlPolicy urlPolicy;

    public BackendProber(RestClient.Builder builder, PollerProperties props, BackendUrlPolicy urlPolicy) {
        this.urlPolicy = urlPolicy;
        this.healthClient = builder.clone().requestFactory(factory(props.healthTimeout())).build();
        this.metricsClient = builder.clone().requestFactory(factory(props.metricsTimeout())).build();
    }

    /** HTTP/1.1 JDK client factory whose timeout bounds connect and the whole response. */
    public static JdkClientHttpRequestFactory factory(Duration timeout) {
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory f = new JdkClientHttpRequestFactory(http);
        f.setReadTimeout(timeout); // whole-response timeout
        return f;
    }

    public ProbeResult probe(Target t) {
        Instant checkedAt = Instant.now();
        // Re-checked on every probe: a host name may have been re-pointed at a blocked address since registration.
        var blocked = urlPolicy.violation(t.baseUrl());
        if (blocked.isPresent()) {
            return new ProbeResult(t, checkedAt, false, "blocked by backend URL policy: baseUrl " + blocked.get(),
                    null, null);
        }
        try {
            healthClient.get().uri(t.baseUrl() + t.healthEndpoint()).retrieve().toBodilessEntity();
        } catch (Exception e) {
            return new ProbeResult(t, checkedAt, false, describe(e), null, null);
        }
        try {
            BackendMetricsPayload payload = metricsClient.get().uri(t.baseUrl() + t.metricsEndpoint())
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(BackendMetricsPayload.class);
            if (payload == null) {
                return new ProbeResult(t, checkedAt, true, null, null, "empty /metrics body");
            }
            return new ProbeResult(t, checkedAt, true, null, sanitize(payload, Instant.now()), null);
        } catch (Exception e) {
            return new ProbeResult(t, checkedAt, true, null, null, describe(e));
        }
    }

    /** Clamps out-of-range values (CONTRACTS.md §1) and drops NaN/infinite ones. */
    static SmoothedMetrics sanitize(BackendMetricsPayload p, Instant now) {
        Instant ts = p.timestamp();
        // Trust the backend clock only if it is within 5 minutes of ours.
        if (ts == null || ts.isAfter(now.plusSeconds(300)) || ts.isBefore(now.minusSeconds(300))) {
            ts = now;
        }
        Integer active = p.activeRequests() == null ? null : Math.max(0, p.activeRequests());
        return new SmoothedMetrics(
                clamp(p.cpuUsage(), 0, 100),
                clamp(p.memoryUsage(), 0, 100),
                clamp(p.responseTimeMs(), 0, Double.MAX_VALUE),
                active,
                clamp(p.errorRate(), 0, 1),
                ts);
    }

    private static Double clamp(Double v, double lo, double hi) {
        if (v == null || v.isNaN() || v.isInfinite()) {
            return null;
        }
        return Math.max(lo, Math.min(hi, v));
    }

    private static String describe(Exception e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
        return msg.length() > 200 ? msg.substring(0, 200) : msg;
    }
}
