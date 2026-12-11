package com.smartlb.gateway.autoscaling;

import com.smartlb.gateway.common.exception.ApiException;
import com.smartlb.gateway.contract.PredictScaleRequest;
import com.smartlb.gateway.contract.PredictScaleResponse;
import com.smartlb.gateway.contract.ScoreRequest;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.ScalingEventLog;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.domain.TrafficEvent;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.monitoring.MetricSmoother;
import com.smartlb.gateway.monitoring.PollerProperties;
import com.smartlb.gateway.monitoring.SmoothedMetrics;
import com.smartlb.gateway.proxy.TrafficStatsService;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.ServerMetricLogRepository;
import com.smartlb.gateway.repository.TrafficEventRepository;
import com.smartlb.gateway.repository.WebsiteRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Autoscaling coordinator (CONTRACTS.md §8). Runs at the end of a website's poll cycle (so it holds that website's
 * cycle lock) when {@code Website.autoscalingEnabled}:
 * <ol>
 *   <li>samples the website's request rate from the proxy counters (one sample per poll interval);</li>
 *   <li>asks ml-engine {@code POST /predict-scale} for a decision (local policy-only fallback if it is down);</li>
 *   <li>adds a gateway-side safety net: when an active server is {@code DEGRADED} and a paused one can be woken,
 *       a {@code HOLD} (from ml-engine or the fallback) becomes a one-server {@code DEGRADED_SERVER_SCALE_UP};</li>
 *   <li>applies it through {@link ServerLifecycleService}: scale-downs wait {@code cooldownSeconds} after the last
 *       scaling action; knee / surge / event / policy scale-ups are not held by the cooldown, only spaced by
 *       {@code scale-up-settle} so the new capacity can show in the metrics before the next one. Struggling-server
 *       scale-ups ({@link #COOLDOWN_GATED_SCALE_UPS}) wait for the cooldown too, so a degraded server wakes the pool
 *       one step at a time instead of all at once.</li>
 * </ol>
 * Request-triggered extra poll cycles do not re-evaluate: decisions follow the poll interval cadence.
 */
@Slf4j
@Service
public class AutoscalingService {

    private final WebsiteRepository websiteRepository;
    private final BackendServerRepository serverRepository;
    private final ServerMetricLogRepository metricLogRepository;
    private final TrafficEventRepository eventRepository;
    private final TrafficStatsService traffic;
    private final MetricSmoother smoother;
    private final MlAutoscaleClient ml;
    private final ServerLifecycleService lifecycle;
    private final AutoscalingProperties props;
    private final PollerProperties pollerProps;
    private final TransactionTemplate readTx;

    /** Scale-up reasons driven by one struggling server rather than pool-wide saturation: spaced by the cooldown. */
    static final java.util.Set<String> COOLDOWN_GATED_SCALE_UPS =
            java.util.Set.of("DEGRADED_SERVER_SCALE_UP", "SERVER_STRESS_SCALE_UP");

    private final Map<UUID, WebsiteState> states = new ConcurrentHashMap<>();

    public AutoscalingService(WebsiteRepository websiteRepository, BackendServerRepository serverRepository,
                              ServerMetricLogRepository metricLogRepository, TrafficEventRepository eventRepository,
                              TrafficStatsService traffic, MetricSmoother smoother, MlAutoscaleClient ml,
                              ServerLifecycleService lifecycle, AutoscalingProperties props,
                              PollerProperties pollerProps, PlatformTransactionManager txManager) {
        this.websiteRepository = websiteRepository;
        this.serverRepository = serverRepository;
        this.metricLogRepository = metricLogRepository;
        this.eventRepository = eventRepository;
        this.traffic = traffic;
        this.smoother = smoother;
        this.ml = ml;
        this.lifecycle = lifecycle;
        this.props = props;
        this.pollerProps = pollerProps;
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
    }

    /** Per-website runtime state, in memory (resets with the gateway). */
    static final class WebsiteState {
        final Deque<Double> rps = new ArrayDeque<>();
        long lastTotal = -1;
        long lastSampleNanos;
        long lastEvaluationNanos;
        volatile AutoscalingDecision last;
        volatile Instant lastActionAt;
        volatile Instant lastScaleUpAt;
    }

    private WebsiteState state(UUID websiteId) {
        return states.computeIfAbsent(websiteId, k -> new WebsiteState());
    }

    // ------------------------------------------------------------------ entry points

    /** Hook at the end of every poll cycle; evaluates at most once per poll interval. Never throws. */
    public Optional<AutoscalingDecision> afterPollCycle(UUID websiteId) {
        try {
            WebsiteState st = state(websiteId);
            sampleRps(websiteId, st, false);
            long gapNanos = Duration.ofMillis(pollerProps.intervalMs()).toNanos() * 8 / 10;
            if (st.lastEvaluationNanos != 0 && System.nanoTime() - st.lastEvaluationNanos < gapNanos) {
                return Optional.empty();
            }
            return evaluate(websiteId);
        } catch (RuntimeException e) {
            log.error("Autoscaling evaluation failed for website {}", websiteId, e);
            return Optional.empty();
        }
    }

    /**
     * Evaluates and applies a decision now (no cadence check). Callers must hold the website's cycle lock.
     *
     * @return empty if autoscaling is off for the website
     */
    public Optional<AutoscalingDecision> evaluate(UUID websiteId) {
        WebsiteState st = state(websiteId);
        Instant now = Instant.now();
        Snapshot snap = readTx.execute(s -> snapshot(websiteId, st, now));
        if (snap == null) {
            st.last = null;
            return Optional.empty();
        }
        st.lastEvaluationNanos = System.nanoTime();

        AutoscalingDecision decision = ml.predict(snap.request())
                .map(r -> fromMl(r, snap))
                .orElseGet(() -> fallback(snap, now));
        decision = degradedGuard(snap, decision);
        decision = apply(websiteId, st, snap, decision, now);
        st.last = decision;
        return Optional.of(decision);
    }

    /** Records a manual pause/wake: it changes the pool, so it starts a cooldown like an automatic action. */
    public void noteManualAction(UUID websiteId) {
        WebsiteState st = state(websiteId);
        st.lastActionAt = Instant.now();
    }

    public Optional<AutoscalingDecision> lastDecision(UUID websiteId) {
        WebsiteState st = states.get(websiteId);
        return st == null ? Optional.empty() : Optional.ofNullable(st.last);
    }

    public List<Double> rpsHistory(UUID websiteId) {
        WebsiteState st = states.get(websiteId);
        if (st == null) {
            return List.of();
        }
        synchronized (st) {
            return List.copyOf(st.rps);
        }
    }

    public Optional<Instant> lastActionAt(UUID websiteId) {
        WebsiteState st = states.get(websiteId);
        return st == null ? Optional.empty() : Optional.ofNullable(st.lastActionAt);
    }

    public void forget(UUID websiteId) {
        states.remove(websiteId);
    }

    /** Test hook: seeds the request-rate series (one value per poll interval, oldest first). */
    void seedRps(UUID websiteId, List<Double> samples) {
        WebsiteState st = state(websiteId);
        synchronized (st) {
            st.rps.clear();
            st.rps.addAll(samples);
            st.lastTotal = totalRequests(websiteId);
            st.lastSampleNanos = System.nanoTime();
        }
    }

    // ------------------------------------------------------------------ request rate

    private long totalRequests(UUID websiteId) {
        TrafficStatsService.WebsiteTraffic t = traffic.peek(websiteId);
        return t == null ? 0 : t.accepted(); // rate-limited requests never reach the pool: not load to scale for
    }

    private void sampleRps(UUID websiteId, WebsiteState st, boolean force) {
        long now = System.nanoTime();
        long total = totalRequests(websiteId);
        synchronized (st) {
            if (st.lastTotal < 0) {
                st.lastTotal = total;
                st.lastSampleNanos = now;
                return;
            }
            double elapsed = (now - st.lastSampleNanos) / 1e9;
            if (!force && elapsed < pollerProps.intervalMs() / 1000.0 * 0.8) {
                return;
            }
            if (elapsed <= 0) {
                return;
            }
            st.rps.addLast(Math.max(0, total - st.lastTotal) / elapsed);
            while (st.rps.size() > props.rpsSamples()) {
                st.rps.removeFirst();
            }
            st.lastTotal = total;
            st.lastSampleNanos = now;
        }
    }

    // ------------------------------------------------------------------ request

    record Snapshot(PredictScaleRequest request, int min, int max, int cooldownSeconds,
                    Map<UUID, BackendServer> servers, List<TrafficEvent> events) {
    }

    private Snapshot snapshot(UUID websiteId, WebsiteState st, Instant now) {
        Website w = websiteRepository.findById(websiteId).orElse(null);
        if (w == null || !w.isAutoscalingEnabled() || !Boolean.TRUE.equals(w.getIsActive())) {
            return null;
        }
        List<BackendServer> pool = serverRepository.findAllByWebsiteIdOrderByServerNameAsc(websiteId);
        if (pool.isEmpty()) {
            return null;
        }
        Instant baselineSince = now.minus(props.baselineWindow());
        List<PredictScaleRequest.Server> servers = new ArrayList<>();
        Map<UUID, BackendServer> byId = new java.util.LinkedHashMap<>();
        for (BackendServer b : pool) {
            byId.put(b.getId(), b);
            boolean routable = b.getStatus().isRoutable();
            ScoreRequest.Metrics metrics = routable
                    ? smoother.get(b.getId(), b.getBaseUrl())
                        .map(m -> withGatewayInFlight(toContract(m), traffic.inFlight(websiteId, b.getId())))
                        .orElse(null)
                    : null;
            List<ScoreRequest.Metrics> history = routable ? history(b.getId()) : List.of();
            Double baseline = routable ? metricLogRepository.findMinResponseTimeSince(b.getId(), baselineSince) : null;
            servers.add(new PredictScaleRequest.Server(b.getId(), b.getServerName(), b.getStatus().name(),
                    b.getAiScore(), b.getConsecutiveFailures(), metrics, history, baseline));
        }
        List<TrafficEvent> events = eventRepository.findAllByWebsiteIdAndEndTimeAfterOrderByStartTimeAsc(websiteId, now);
        List<PredictScaleRequest.Event> evs = events.stream()
                .map(e -> new PredictScaleRequest.Event(e.getEventName(), e.getStartTime(), e.getEndTime(),
                        e.getPreWarmMinutes(), e.getTargetMinServers(), e.getExpectedTrafficMultiplier()))
                .toList();
        List<Double> rps;
        synchronized (st) {
            rps = List.copyOf(st.rps);
        }
        PredictScaleRequest req = new PredictScaleRequest(UUID.randomUUID(), websiteId, servers, rps,
                pollerProps.intervalMs() / 1000.0, props.lookahead().toMillis() / 1000.0,
                w.getMinActiveServers(), w.getMaxActiveServers(), evs, st.lastActionAt, now);
        return new Snapshot(req, w.getMinActiveServers(), w.getMaxActiveServers(), w.getCooldownSeconds(), byId,
                events);
    }

    private List<ScoreRequest.Metrics> history(UUID serverId) {
        List<ScoreRequest.Metrics> h = new ArrayList<>(metricLogRepository
                .findByBackendServerIdOrderByRecordedAtDesc(serverId, PageRequest.of(0, props.historySamples()))
                .stream()
                .map(l -> toContract(MetricSmoother.fromLog(l)))
                .toList());
        Collections.reverse(h);
        return h;
    }

    private static ScoreRequest.Metrics toContract(SmoothedMetrics m) {
        return new ScoreRequest.Metrics(m.cpuUsage(), m.memoryUsage(), m.responseTimeMs(), m.activeConnections(),
                m.errorRate(), m.recordedAt());
    }

    /**
     * Requests in flight are the larger of what the backend reports and what the gateway itself has outstanding on
     * that server right now, so request pressure shows even for backends whose {@code /metrics} under-reports it.
     */
    static ScoreRequest.Metrics withGatewayInFlight(ScoreRequest.Metrics m, int gatewayInFlight) {
        if (gatewayInFlight <= 0 || (m.activeRequests() != null && m.activeRequests() >= gatewayInFlight)) {
            return m;
        }
        return new ScoreRequest.Metrics(m.cpuUsage(), m.memoryUsage(), m.responseTimeMs(), gatewayInFlight,
                m.errorRate(), m.recordedAt());
    }

    // ------------------------------------------------------------------ decisions

    /**
     * Safety net that does not depend on the model: an active server is {@code DEGRADED}, a paused server is
     * available and the pool is below {@code maxActiveServers}, yet the decision is {@code HOLD} (ml-engine
     * disagreed, or is down and the fallback never scales on load). Wake one paused server.
     */
    static AutoscalingDecision degradedGuard(Snapshot snap, AutoscalingDecision d) {
        if (d.action() != null && !"HOLD".equals(d.action())) {
            return d;
        }
        List<BackendServer> active = snap.servers().values().stream().filter(b -> b.getStatus().isRoutable()).toList();
        List<String> degraded = active.stream().filter(b -> b.getStatus() == ServerStatus.DEGRADED)
                .map(BackendServer::getServerName).sorted().toList();
        BackendServer next = snap.servers().values().stream()
                .filter(b -> b.getStatus() == ServerStatus.PAUSED)
                .min(Comparator.comparing(BackendServer::getServerName))
                .orElse(null);
        int max = Math.max(snap.min(), snap.max());
        if (degraded.isEmpty() || next == null || active.size() >= max) {
            return d;
        }
        String explanation = String.join(", ", degraded) + (degraded.size() == 1 ? " is" : " are")
                + " DEGRADED while " + active.size() + " of at most " + max + " server(s) are active; waking "
                + next.getServerName() + " (gateway safety net"
                + (d.currentSaturation() == null ? ")." : ", pool saturation "
                        + Math.round(d.currentSaturation() * 100) + "%).");
        return new AutoscalingDecision(d.evaluatedAt(), d.source(), d.modelVersion(), "SCALE_UP",
                "DEGRADED_SERVER_SCALE_UP", explanation, d.currentSaturation(), d.predictedSaturation(),
                d.currentRps(), d.predictedRps(), d.confidence(), active.size(), active.size() + 1,
                d.latencyElasticity(), d.kneeSaturation(), d.comfortSaturation(), d.activeEvent(),
                List.of(next.getId()), List.of(next.getServerName()), null, d.servers());
    }

    private static AutoscalingDecision fromMl(PredictScaleResponse r, Snapshot snap) {
        List<UUID> targets = r.targetServerIds() == null ? List.of() : r.targetServerIds();
        List<AutoscalingDecision.ServerSaturation> servers = r.servers() == null ? List.of() : r.servers().stream()
                .map(s -> new AutoscalingDecision.ServerSaturation(s.serverId(), s.serverName(), s.status(),
                        s.saturation()))
                .toList();
        return new AutoscalingDecision(r.evaluatedAt() != null ? r.evaluatedAt() : Instant.now(), "ML_ENGINE",
                r.modelVersion(), r.action(), r.reason(), r.explanation(), r.currentSaturation(),
                r.predictedSaturation(), r.currentRps(), r.predictedRps(), r.confidence(), r.activeServers(),
                r.desiredActiveServers(), r.latencyElasticity(), r.kneeSaturation(), r.comfortSaturation(),
                r.activeEvent(), targets, names(targets, snap), null, servers);
    }

    /** ml-engine down: keep only the hard guarantees (policy bounds, scheduled-event floors). Never scales on load. */
    private static AutoscalingDecision fallback(Snapshot snap, Instant now) {
        List<BackendServer> active = snap.servers().values().stream().filter(b -> b.getStatus().isRoutable()).toList();
        List<BackendServer> paused = snap.servers().values().stream()
                .filter(b -> b.getStatus() == ServerStatus.PAUSED)
                .sorted(Comparator.comparing(BackendServer::getServerName))
                .toList();
        int n = active.size();
        int min = Math.min(snap.min(), snap.max());
        int max = Math.max(snap.min(), snap.max());
        TrafficEvent event = snap.events().stream()
                .filter(e -> e.phaseAt(now) == TrafficEvent.Phase.PRE_WARMING || e.phaseAt(now) == TrafficEvent.Phase.ACTIVE)
                .max(Comparator.comparingInt(TrafficEvent::getTargetMinServers))
                .orElse(null);
        int floor = event == null ? min : Math.max(min, Math.min(max, event.getTargetMinServers()));

        String action = "HOLD";
        String reason = "ML_ENGINE_UNAVAILABLE";
        String explanation = "ml-engine is unreachable: holding the pool (policy bounds and scheduled events still apply).";
        List<UUID> targets = List.of();
        if (n < floor && !paused.isEmpty()) {
            int wake = Math.min(paused.size(), Math.min(floor, max) - n);
            targets = paused.subList(0, Math.max(0, wake)).stream().map(BackendServer::getId).toList();
            action = targets.isEmpty() ? "HOLD" : "SCALE_UP";
            reason = event != null && floor > min ? "PREDICTIVE_SCHEDULED_EVENT" : "POLICY_MIN_ACTIVE_SERVERS";
            explanation = event != null && floor > min
                    ? "'" + event.getEventName() + "' needs at least " + floor + " active server(s) (fallback policy)."
                    : n + " active server(s) is below the minimum of " + min + " (fallback policy).";
        } else if (n > max) {
            BackendServer victim = active.stream().min(Comparator.comparingDouble(BackendServer::getAiScore)).orElse(null);
            if (victim != null) {
                action = "SCALE_DOWN";
                reason = "POLICY_MAX_ACTIVE_SERVERS";
                explanation = n + " active server(s) exceeds the maximum of " + max + " (fallback policy).";
                targets = List.of(victim.getId());
            }
        }
        return new AutoscalingDecision(now, "FALLBACK", "gateway-policy-fallback-1", action, reason, explanation,
                null, null, null, null, null, n, Math.max(n, floor), null, null, null,
                event == null ? null : event.getEventName(), targets, names(targets, snap), null, List.of());
    }

    private static List<String> names(List<UUID> ids, Snapshot snap) {
        return ids.stream().map(id -> snap.servers().containsKey(id) ? snap.servers().get(id).getServerName()
                : id.toString()).toList();
    }

    // ------------------------------------------------------------------ apply

    private AutoscalingDecision apply(UUID websiteId, WebsiteState st, Snapshot snap, AutoscalingDecision d,
                                      Instant now) {
        String action = d.action() == null ? "HOLD" : d.action();
        if ("HOLD".equals(action) || d.targetServerIds().isEmpty()) {
            return d.withOutcome("NO_ACTION", d.targetServerNames());
        }
        ScalingContext ctx = new ScalingContext(ScalingEventLog.Trigger.AUTOSCALER, d.reason(), d.explanation(),
                d.currentSaturation(), d.predictedSaturation(), d.predictedRps(), d.confidence(), d.modelVersion());
        long active = snap.servers().values().stream().filter(b -> b.getStatus().isRoutable()).count();

        if ("SCALE_UP".equals(action)) {
            if (st.lastScaleUpAt != null && now.isBefore(st.lastScaleUpAt.plus(props.scaleUpSettle()))) {
                return d.withOutcome("SETTLING", d.targetServerNames());
            }
            boolean gated = COOLDOWN_GATED_SCALE_UPS.contains(d.reason());
            if (gated && st.lastActionAt != null && now.isBefore(st.lastActionAt.plusSeconds(snap.cooldownSeconds()))) {
                return d.withOutcome("COOLDOWN", d.targetServerNames());
            }
            List<UUID> targets = gated ? d.targetServerIds().subList(0, 1) : d.targetServerIds();
            List<String> woken = new ArrayList<>();
            for (UUID id : targets) {
                BackendServer b = snap.servers().get(id);
                if (b == null || b.getStatus() != ServerStatus.PAUSED || active >= Math.max(snap.max(), 1)) {
                    continue;
                }
                try {
                    lifecycle.wake(websiteId, id, ctx);
                    woken.add(b.getServerName());
                    active++;
                } catch (ApiException e) {
                    log.info("Autoscaler could not wake {}: {}", b.getServerName(), e.getMessage());
                }
            }
            if (woken.isEmpty()) {
                return d.withOutcome("REJECTED", d.targetServerNames());
            }
            st.lastActionAt = now;
            st.lastScaleUpAt = now;
            return d.withOutcome("APPLIED", woken);
        }

        if ("SCALE_DOWN".equals(action)) {
            if (st.lastActionAt != null && now.isBefore(st.lastActionAt.plusSeconds(snap.cooldownSeconds()))) {
                return d.withOutcome("COOLDOWN", d.targetServerNames());
            }
            UUID id = d.targetServerIds().get(0);
            BackendServer b = snap.servers().get(id);
            boolean overMax = active > Math.max(snap.min(), snap.max());
            if (b == null || !b.getStatus().isRoutable() || (active - 1 < snap.min() && !overMax)) {
                return d.withOutcome("REJECTED", d.targetServerNames());
            }
            try {
                lifecycle.pause(websiteId, id, ctx);
            } catch (ApiException e) {
                log.info("Autoscaler could not pause {}: {}", b.getServerName(), e.getMessage());
                return d.withOutcome("REJECTED", d.targetServerNames());
            }
            st.lastActionAt = Instant.now();
            return d.withOutcome("APPLIED", List.of(b.getServerName()));
        }
        return d.withOutcome("NO_ACTION", d.targetServerNames());
    }
}
