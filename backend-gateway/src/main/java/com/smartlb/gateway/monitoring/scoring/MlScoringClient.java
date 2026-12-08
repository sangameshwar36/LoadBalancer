package com.smartlb.gateway.monitoring.scoring;

import com.smartlb.gateway.config.MlEngineProperties;
import com.smartlb.gateway.contract.ScoreRequest;
import com.smartlb.gateway.contract.ScoreResponse;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.monitoring.BackendProber;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Calls {@code POST {ml-engine}/score} (CONTRACTS.md §2). On any failure (unreachable, timeout, non-2xx,
 * malformed body) the {@link LocalFallbackScorer} scores the whole pool instead; a server missing from an
 * otherwise valid response is scored by the fallback individually. Never throws.
 */
@Slf4j
@Component
public class MlScoringClient {

    private final RestClient client;
    private final LocalFallbackScorer fallback;
    private final AtomicBoolean available = new AtomicBoolean(true);

    public MlScoringClient(RestClient.Builder builder, MlEngineProperties props, LocalFallbackScorer fallback) {
        this.client = builder.clone()
                .baseUrl(props.baseUrl())
                .requestFactory(BackendProber.factory(props.timeout()))
                .build();
        this.fallback = fallback;
    }

    public ScoringOutcome score(ScoreRequest request) {
        ScoreResponse response;
        try {
            response = client.post().uri("/score")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(ScoreResponse.class);
            if (response == null || response.scores() == null) {
                throw new IllegalStateException("empty /score response");
            }
        } catch (Exception e) {
            // Warn once per outage, not every 5 s per website.
            if (available.compareAndSet(true, false)) {
                log.warn("ml-engine unavailable ({}); using local fallback scoring until it recovers",
                        rootCause(e));
            } else {
                log.debug("ml-engine still unavailable: {}", rootCause(e));
            }
            return fallback.scoreAll(request);
        }
        if (available.compareAndSet(false, true)) {
            log.info("ml-engine reachable again; AI scoring resumed");
        }

        Map<UUID, ScoreResponse.ServerScore> byId = new HashMap<>();
        response.scores().forEach(s -> byId.put(s.serverId(), s));

        Map<UUID, ScoringOutcome.ServerResult> out = new LinkedHashMap<>();
        for (ScoreRequest.ServerSnapshot s : request.servers()) {
            ScoreResponse.ServerScore scored = byId.get(s.serverId());
            out.put(s.serverId(), scored == null ? fallback.score(s) : toResult(scored));
        }
        return new ScoringOutcome(ScoringOutcome.Source.ML_ENGINE, response.modelVersion(), out);
    }

    private static ScoringOutcome.ServerResult toResult(ScoreResponse.ServerScore s) {
        ServerStatus rec;
        try {
            rec = s.recommendedStatus() == null ? null : ServerStatus.valueOf(s.recommendedStatus());
        } catch (IllegalArgumentException e) {
            rec = null;
        }
        double score = Double.isNaN(s.score()) ? 0.0 : Math.max(0.0, Math.min(100.0, s.score()));
        return new ScoringOutcome.ServerResult(score, rec, s.reason());
    }

    private static String rootCause(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.getClass().getSimpleName()
                : root.getClass().getSimpleName() + ": " + root.getMessage();
    }
}
