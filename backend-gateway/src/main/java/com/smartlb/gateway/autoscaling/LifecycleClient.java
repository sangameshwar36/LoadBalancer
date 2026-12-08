package com.smartlb.gateway.autoscaling;

import com.smartlb.gateway.monitoring.BackendProber;
import com.smartlb.gateway.security.BackendUrlPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Best-effort lifecycle hooks on a backend: {@code POST {baseUrl}/lifecycle/pause|resume} (CONTRACTS.md §8). A
 * backend that does not implement them (404, 405, connection refused, ...) still works: the gateway's own routing
 * state is what parks it. Every call is checked against the backend URL policy first. Never throws.
 */
@Slf4j
@Component
public class LifecycleClient {

    private final RestClient client;
    private final BackendUrlPolicy urlPolicy;

    public LifecycleClient(RestClient.Builder builder, AutoscalingProperties props, BackendUrlPolicy urlPolicy) {
        this.client = builder.clone().requestFactory(BackendProber.factory(props.lifecycleTimeout())).build();
        this.urlPolicy = urlPolicy;
    }

    /** @return true if the backend acknowledged with 2xx */
    public boolean pause(String baseUrl) {
        return post(baseUrl, "/lifecycle/pause");
    }

    public boolean resume(String baseUrl) {
        return post(baseUrl, "/lifecycle/resume");
    }

    /** {@code GET baseUrl + healthEndpoint}: any 2xx passes. */
    public boolean healthy(String baseUrl, String healthEndpoint) {
        if (urlPolicy.violation(baseUrl).isPresent()) {
            return false;
        }
        try {
            client.get().uri(baseUrl + healthEndpoint).retrieve().toBodilessEntity();
            return true;
        } catch (Exception e) {
            log.debug("Wake-up health check of {} failed: {}", baseUrl, e.toString());
            return false;
        }
    }

    private boolean post(String baseUrl, String path) {
        if (urlPolicy.violation(baseUrl).isPresent()) {
            return false;
        }
        try {
            client.post().uri(baseUrl + path).retrieve().toBodilessEntity();
            return true;
        } catch (Exception e) {
            log.debug("{}{} not acknowledged (ignored): {}", baseUrl, path, e.toString());
            return false;
        }
    }
}
