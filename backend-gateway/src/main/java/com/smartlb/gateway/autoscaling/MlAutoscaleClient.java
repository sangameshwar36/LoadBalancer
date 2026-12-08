package com.smartlb.gateway.autoscaling;

import com.smartlb.gateway.config.MlEngineProperties;
import com.smartlb.gateway.contract.PredictScaleRequest;
import com.smartlb.gateway.contract.PredictScaleResponse;
import com.smartlb.gateway.monitoring.BackendProber;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** Calls {@code POST {ml-engine}/predict-scale} (CONTRACTS.md §7). Empty on any failure; never throws. */
@Slf4j
@Component
public class MlAutoscaleClient {

    private final RestClient client;
    private final AtomicBoolean available = new AtomicBoolean(true);

    public MlAutoscaleClient(RestClient.Builder builder, MlEngineProperties props) {
        this.client = builder.clone()
                .baseUrl(props.baseUrl())
                .requestFactory(BackendProber.factory(props.timeout()))
                .build();
    }

    public Optional<PredictScaleResponse> predict(PredictScaleRequest request) {
        try {
            PredictScaleResponse r = client.post().uri("/predict-scale")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(PredictScaleResponse.class);
            if (r == null || r.action() == null) {
                throw new IllegalStateException("empty /predict-scale response");
            }
            if (available.compareAndSet(false, true)) {
                log.info("ml-engine /predict-scale reachable again; AI autoscaling resumed");
            }
            return Optional.of(r);
        } catch (Exception e) {
            if (available.compareAndSet(true, false)) {
                log.warn("ml-engine /predict-scale unavailable ({}); autoscaling keeps only policy bounds and "
                        + "scheduled events until it recovers", e.toString());
            }
            return Optional.empty();
        }
    }
}
