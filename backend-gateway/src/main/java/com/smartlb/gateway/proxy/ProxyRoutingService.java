package com.smartlb.gateway.proxy;

import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.RoutingStrategy;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.monitoring.HealthTransitions;
import com.smartlb.gateway.monitoring.PollerProperties;
import com.smartlb.gateway.ratelimit.RateLimitPolicy;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.WebsiteRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Host-header resolution, backend selection ({@code AI_WEIGHTED} / {@code ROUND_ROBIN}) and passive failure
 * marking for the reverse proxy.
 * <ul>
 *   <li><b>AI_WEIGHTED</b>: weighted random pick, probability proportional to {@code aiScore}. A server with
 *       score 80 gets about 1.6× the traffic of one with 50, but every candidate keeps receiving some traffic,
 *       so load is never herded onto one node.</li>
 *   <li><b>ROUND_ROBIN</b>: per-website {@link AtomicInteger} cursor over the candidates in server-name order.</li>
 * </ul>
 * Candidates are {@code HEALTHY}/{@code DEGRADED} servers with {@code aiScore > 0}. If every routable server has
 * score 0 (possible only transiently), they share traffic evenly rather than the site going dark.
 */
@Slf4j
@Service
public class ProxyRoutingService {

    private final WebsiteRepository websiteRepository;
    private final BackendServerRepository serverRepository;
    private final PollerProperties pollerProps;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final Map<UUID, AtomicInteger> roundRobinCursors = new ConcurrentHashMap<>();

    public ProxyRoutingService(WebsiteRepository websiteRepository, BackendServerRepository serverRepository,
                               PollerProperties pollerProps, PlatformTransactionManager txManager) {
        this.websiteRepository = websiteRepository;
        this.serverRepository = serverRepository;
        this.pollerProps = pollerProps;
        this.tx = new TransactionTemplate(txManager);
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
    }

    // ------------------------------------------------------------------ resolution

    /**
     * Normalizes a raw {@code Host} header value: lower-case, port and trailing dot removed,
     * IPv6 brackets kept. Returns an empty string for a missing header.
     */
    public static String normalizeHostHeader(String host) {
        if (host == null) {
            return "";
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            return end > 0 ? h.substring(0, end + 1) : h;
        }
        int colon = h.indexOf(':');
        if (colon >= 0) {
            h = h.substring(0, colon);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }

    /**
     * @return the website and its candidates; {@code candidates} is empty when no server is routable (caller
     *         answers 503 so the request still shows up in the website's traffic stats)
     * @throws ProxyRejectedException 404 if no active website has this host
     */
    public ResolvedRoute resolve(String rawHost) {
        String host = normalizeHostHeader(rawHost);
        ResolvedRoute route = host.isEmpty() ? null : readTx.execute(s -> websiteRepository
                .findByDomainHostIgnoreCaseAndIsActiveTrue(host)
                .map(ProxyRoutingService::snapshot)
                .orElse(null));
        if (route == null) {
            throw new ProxyRejectedException(HttpStatus.NOT_FOUND,
                    "No active website registered for host: " + (host.isEmpty() ? "(none)" : host));
        }
        return route;
    }

    private static ResolvedRoute snapshot(Website w) {
        List<RouteTarget> routable = w.getBackendServers().stream()
                .filter(b -> b.getStatus().isRoutable())
                .sorted(Comparator.comparing(BackendServer::getServerName).thenComparing(BackendServer::getBaseUrl))
                .map(b -> new RouteTarget(b.getId(), b.getServerName(), b.getBaseUrl(), b.getStatus(),
                        b.getAiScore()))
                .toList();
        List<RouteTarget> scored = routable.stream().filter(t -> t.aiScore() > 0).toList();
        return new ResolvedRoute(w.getId(), w.getName(), w.getRoutingStrategy(),
                scored.isEmpty() ? routable : scored, RateLimitPolicy.from(w));
    }

    // ------------------------------------------------------------------ selection

    /** The first server to try for this request. */
    public RouteTarget selectPrimary(ResolvedRoute route) {
        List<RouteTarget> c = route.candidates();
        if (c.size() == 1) {
            return c.get(0);
        }
        if (route.strategy() == RoutingStrategy.ROUND_ROBIN) {
            AtomicInteger cursor = roundRobinCursors.computeIfAbsent(route.websiteId(), k -> new AtomicInteger());
            return c.get(Math.floorMod(cursor.getAndIncrement(), c.size()));
        }
        return weightedPick(c);
    }

    /**
     * The server for the single transparent retry: the next-best candidate other than {@code failed}
     * (highest {@code aiScore} for AI_WEIGHTED, the next one in rotation order for ROUND_ROBIN).
     */
    public Optional<RouteTarget> selectRetry(ResolvedRoute route, RouteTarget failed) {
        List<RouteTarget> others = route.candidates().stream()
                .filter(t -> !t.serverId().equals(failed.serverId()))
                .toList();
        if (others.isEmpty()) {
            return Optional.empty();
        }
        if (route.strategy() == RoutingStrategy.ROUND_ROBIN) {
            int idx = route.candidates().indexOf(failed);
            return Optional.of(route.candidates().get((idx + 1) % route.candidates().size()));
        }
        return others.stream().max(Comparator.comparingDouble(RouteTarget::aiScore));
    }

    static RouteTarget weightedPick(List<RouteTarget> candidates) {
        double total = candidates.stream().mapToDouble(t -> Math.max(0, t.aiScore())).sum();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        if (total <= 0) {
            return candidates.get(rnd.nextInt(candidates.size()));
        }
        double r = rnd.nextDouble(total);
        for (RouteTarget t : candidates) {
            r -= Math.max(0, t.aiScore());
            if (r < 0) {
                return t;
            }
        }
        return candidates.get(candidates.size() - 1); // floating-point remainder
    }

    // ------------------------------------------------------------------ passive health

    /**
     * Records a failed forward (connection error, timeout or 502/503/504) with the same state machine as a failed
     * health probe: {@code consecutiveFailures + 1}, {@code DEGRADED}, and {@code CIRCUIT_OPEN} with
     * {@code aiScore 0} at the failure threshold (default 3). The row is locked so concurrent failures all count.
     * Never throws: bookkeeping must not break the client's request.
     */
    public void recordPassiveFailure(RouteTarget target, String reason) {
        try {
            tx.executeWithoutResult(s -> serverRepository.findByIdForUpdate(target.serverId())
                    .filter(b -> b.getBaseUrl().equals(target.baseUrl())) // re-pointed meanwhile: not its fault
                    .ifPresent(b -> {
                        var outcome = HealthTransitions.onHealthFailure(b, pollerProps.failureThreshold());
                        if (outcome == HealthTransitions.Outcome.CIRCUIT_OPENED) {
                            log.warn("Backend {} ({}) failed {} consecutive requests/checks: circuit OPEN ({})",
                                    b.getServerName(), b.getBaseUrl(), b.getConsecutiveFailures(), reason);
                        } else {
                            log.info("Passive failure on backend {} ({}), {} consecutive: {}",
                                    b.getServerName(), b.getBaseUrl(), b.getConsecutiveFailures(), reason);
                        }
                    }));
        } catch (RuntimeException e) {
            log.error("Could not record passive failure for backend {}", target.serverId(), e);
        }
    }
}
