package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.autoscaling.AutoscalingService;
import com.smartlb.gateway.contract.ScoreRequest;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.ServerMetricLog;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.monitoring.BackendProber.ProbeResult;
import com.smartlb.gateway.monitoring.BackendProber.Target;
import com.smartlb.gateway.monitoring.scoring.MlScoringClient;
import com.smartlb.gateway.monitoring.scoring.ScoringOutcome;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.ServerMetricLogRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * One poll + rescore cycle for one website. Callers must serialize cycles per website
 * ({@link MetricCollectionCoordinator} does). Phases:
 * <ol>
 *   <li>read: detached snapshot of the pool (short read-only transaction)</li>
 *   <li>probe: {@code /health} then {@code /metrics} of every server in parallel, no transaction open</li>
 *   <li>apply: circuit-breaker transitions, raw {@link ServerMetricLog} rows, EMA smoothing</li>
 *   <li>score: {@code POST /score} to ml-engine (local fallback on failure), no transaction open</li>
 *   <li>apply: {@code aiScore} and HEALTHY/DEGRADED per server</li>
 *   <li>autoscale: {@link AutoscalingService#afterPollCycle} (only for websites with autoscaling enabled)</li>
 * </ol>
 * DRAINING / PAUSED servers are skipped by the probe and scoring phases (their score stays 0).
 * Servers deleted, or whose {@code baseUrl} changed, while a cycle is in flight are skipped.
 */
@Slf4j
@Service
public class ServerPollerService {

    private final BackendServerRepository serverRepository;
    private final ServerMetricLogRepository metricLogRepository;
    private final BackendProber prober;
    private final MlScoringClient scoringClient;
    private final MetricSmoother smoother;
    private final PollerProperties props;
    private final PollerExecutors executors;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final AutoscalingService autoscaling;

    public ServerPollerService(BackendServerRepository serverRepository, ServerMetricLogRepository metricLogRepository,
                               BackendProber prober, MlScoringClient scoringClient, MetricSmoother smoother,
                               PollerProperties props, PollerExecutors executors,
                               PlatformTransactionManager txManager, AutoscalingService autoscaling) {
        this.autoscaling = autoscaling;
        this.serverRepository = serverRepository;
        this.metricLogRepository = metricLogRepository;
        this.prober = prober;
        this.scoringClient = scoringClient;
        this.smoother = smoother;
        this.props = props;
        this.executors = executors;
        this.tx = new TransactionTemplate(txManager);
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
    }

    public PollCycleResult pollWebsite(UUID websiteId, PollTrigger trigger) {
        Instant startedAt = Instant.now();
        long t0 = System.nanoTime();

        // DRAINING / PAUSED servers are parked by the autoscaler: not probed until woken (CONTRACTS.md §8).
        List<Target> targets = readTx.execute(s -> serverRepository.findAllByWebsiteIdOrderByServerNameAsc(websiteId)
                .stream()
                .filter(b -> !b.getStatus().isParked())
                .map(b -> new Target(b.getId(), b.getServerName(), b.getBaseUrl(), b.getHealthEndpoint(),
                        b.getMetricsEndpoint(), b.getStatus()))
                .toList());
        if (targets == null || targets.isEmpty()) {
            autoscaling.afterPollCycle(websiteId); // a fully paused pool can still need a wake-up
            return new PollCycleResult(websiteId, trigger, startedAt, elapsedMs(t0), 0, 0, 0, 0, null, null);
        }

        List<ProbeResult> probes = probeAll(targets);
        Map<UUID, Long> sampleIds = new HashMap<>();
        ScoreRequest scoreRequest = tx.execute(s -> applyProbes(websiteId, probes, sampleIds));
        ScoringOutcome outcome = scoreRequest.servers().isEmpty()
                ? new ScoringOutcome(ScoringOutcome.Source.ML_ENGINE, null, Map.of())
                : scoringClient.score(scoreRequest);
        int[] counts = tx.execute(s -> applyScores(websiteId, outcome, sampleIds));

        PollCycleResult result = new PollCycleResult(websiteId, trigger, startedAt, elapsedMs(t0),
                targets.size(), counts[0], counts[1], counts[2], outcome.source(), outcome.modelVersion());
        log.debug("Poll cycle {}", result);
        autoscaling.afterPollCycle(websiteId); // no-op unless the website has autoscaling enabled
        return result;
    }

    // ------------------------------------------------------------------ phase 2: HTTP

    private List<ProbeResult> probeAll(List<Target> targets) {
        long budgetMs = props.healthTimeout().toMillis() + props.metricsTimeout().toMillis() + 2000;
        List<CompletableFuture<ProbeResult>> futures = new ArrayList<>(targets.size());
        for (Target t : targets) {
            CompletableFuture<ProbeResult> f;
            try {
                f = CompletableFuture.supplyAsync(() -> prober.probe(t), executors.getHttpExecutor());
            } catch (RejectedExecutionException e) { // pool saturated: probe on this thread instead
                f = CompletableFuture.completedFuture(prober.probe(t));
            }
            futures.add(f.orTimeout(budgetMs, TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> new ProbeResult(t, Instant.now(), false, "probe aborted: " + ex, null, null)));
        }
        return futures.stream().map(CompletableFuture::join).toList();
    }

    // ------------------------------------------------------------------ phase 3: health + metrics

    /** @param sampleIds filled with server id -> id of the {@link ServerMetricLog} row stored this cycle */
    private ScoreRequest applyProbes(UUID websiteId, List<ProbeResult> probes, Map<UUID, Long> sampleIds) {
        Map<UUID, BackendServer> servers = loadPool(websiteId);

        for (ProbeResult r : probes) {
            BackendServer server = servers.get(r.target().serverId());
            if (server == null || !server.getBaseUrl().equals(r.target().baseUrl()) || server.getStatus().isParked()) {
                continue; // deleted, re-pointed or parked while we were probing
            }
            server.setLastCheckedAt(r.checkedAt());

            if (r.healthy()) {
                if (HealthTransitions.onHealthSuccess(server) == HealthTransitions.Outcome.RECOVERED) {
                    smoother.forget(server.getId()); // pre-outage averages are stale
                    log.info("Backend {} ({}) recovered: circuit closed", server.getServerName(), server.getBaseUrl());
                }
            } else {
                var outcome = HealthTransitions.onHealthFailure(server, props.failureThreshold());
                if (outcome == HealthTransitions.Outcome.CIRCUIT_OPENED) {
                    log.warn("Backend {} ({}) failed {} consecutive health checks: circuit OPEN ({})",
                            server.getServerName(), server.getBaseUrl(), server.getConsecutiveFailures(),
                            r.healthError());
                } else {
                    log.debug("Health check failed for {} ({}): {}", server.getServerName(), server.getBaseUrl(),
                            r.healthError());
                }
            }

            if (r.metrics() != null) {
                UUID id = server.getId();
                smoother.update(id, server.getBaseUrl(), r.metrics(),
                        () -> metricLogRepository.findFirstByBackendServerIdOrderByRecordedAtDesc(id));
                sampleIds.put(id, metricLogRepository.save(toLog(server, r.metrics())).getId());
            } else if (r.metricsError() != null) {
                log.debug("Metrics fetch failed for {} ({}): {}", server.getServerName(), server.getBaseUrl(),
                        r.metricsError());
            }
        }
        return buildScoreRequest(websiteId, servers.values());
    }

    private ScoreRequest buildScoreRequest(UUID websiteId, Iterable<BackendServer> servers) {
        List<ScoreRequest.ServerSnapshot> snapshots = new ArrayList<>();
        String strategy = null;
        for (BackendServer b : servers) {
            if (strategy == null) {
                strategy = b.getWebsite().getRoutingStrategy().name();
            }
            if (b.getStatus().isParked()) {
                continue; // not part of the routable pool; older ml-engines would also reject the status
            }
            boolean routable = b.getStatus().isRoutable();
            ScoreRequest.Metrics metrics = routable
                    ? smoother.get(b.getId(), b.getBaseUrl()).map(ServerPollerService::toContract).orElse(null)
                    : null;
            List<ScoreRequest.Metrics> history = routable && props.historySamples() > 0
                    ? recentHistory(b.getId())
                    : List.of();
            snapshots.add(new ScoreRequest.ServerSnapshot(b.getId(), b.getServerName(), b.getStatus().name(),
                    b.getConsecutiveFailures(), b.getAiScore(), metrics, history));
        }
        return new ScoreRequest(UUID.randomUUID(), websiteId, strategy, snapshots);
    }

    private List<ScoreRequest.Metrics> recentHistory(UUID serverId) {
        List<ScoreRequest.Metrics> history = new ArrayList<>(metricLogRepository
                .findByBackendServerIdOrderByRecordedAtDesc(serverId, PageRequest.of(0, props.historySamples()))
                .stream()
                .map(l -> toContract(MetricSmoother.fromLog(l)))
                .toList());
        Collections.reverse(history); // oldest first
        return history;
    }

    // ------------------------------------------------------------------ phase 5: scores

    /** @return {healthy, degraded, unavailable} */
    private int[] applyScores(UUID websiteId, ScoringOutcome outcome, Map<UUID, Long> sampleIds) {
        int healthy = 0, degraded = 0, unavailable = 0;
        for (BackendServer server : loadPool(websiteId).values()) {
            if (!server.getStatus().isRoutable()) {
                server.setAiScore(0.0); // zero-score rule (DOWN, CIRCUIT_OPEN, DRAINING, PAUSED)
                if (!server.getStatus().isParked()) {
                    unavailable++;
                }
                continue;
            }
            ScoringOutcome.ServerResult r = outcome.scores().get(server.getId());
            if (r != null) {
                server.setAiScore(r.score());
                if (server.getConsecutiveFailures() > 0) {
                    server.setStatus(ServerStatus.DEGRADED); // recent health failures dominate
                } else if (r.recommendedStatus() != null && r.recommendedStatus().isRoutable()) {
                    server.setStatus(r.recommendedStatus()); // ml-engine decides HEALTHY vs DEGRADED only
                }
            }
            Long sampleId = sampleIds.get(server.getId());
            if (sampleId != null) { // stamp this cycle's sample so history can chart the score over time
                metricLogRepository.findById(sampleId).ifPresent(l -> l.setAiScore(server.getAiScore()));
            }
            if (server.getStatus() == ServerStatus.HEALTHY) {
                healthy++;
            } else {
                degraded++;
            }
        }
        return new int[]{healthy, degraded, unavailable};
    }

    // ------------------------------------------------------------------ helpers

    private Map<UUID, BackendServer> loadPool(UUID websiteId) {
        Map<UUID, BackendServer> map = new LinkedHashMap<>();
        serverRepository.findAllByWebsiteIdOrderByServerNameAsc(websiteId).forEach(b -> map.put(b.getId(), b));
        return map;
    }

    private static ServerMetricLog toLog(BackendServer server, SmoothedMetrics raw) {
        ServerMetricLog log = new ServerMetricLog();
        log.setBackendServer(server);
        log.setCpuUsage(raw.cpuUsage());
        log.setMemoryUsage(raw.memoryUsage());
        log.setResponseTimeMs(raw.responseTimeMs());
        log.setActiveConnections(raw.activeConnections());
        log.setErrorRate(raw.errorRate());
        log.setRecordedAt(raw.recordedAt());
        return log;
    }

    static ScoreRequest.Metrics toContract(SmoothedMetrics m) {
        return new ScoreRequest.Metrics(m.cpuUsage(), m.memoryUsage(), m.responseTimeMs(), m.activeConnections(),
                m.errorRate(), m.recordedAt());
    }

    private static long elapsedMs(long t0) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
    }
}
