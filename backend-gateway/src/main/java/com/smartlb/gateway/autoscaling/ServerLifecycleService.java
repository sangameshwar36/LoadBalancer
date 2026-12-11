package com.smartlb.gateway.autoscaling;

import com.smartlb.gateway.common.exception.ApiException;
import com.smartlb.gateway.common.exception.ConflictException;
import com.smartlb.gateway.common.exception.NotFoundException;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.ScalingEventLog;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.monitoring.MetricSmoother;
import com.smartlb.gateway.monitoring.PollerProperties;
import com.smartlb.gateway.proxy.TrafficStatsService;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.ScalingEventLogRepository;
import com.smartlb.gateway.server.dto.BackendServerResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Graceful lifecycle transitions of one backend (CONTRACTS.md §8), shared by the autoscaler and the manual
 * pause / wake endpoints. Callers hold the website's poll-cycle lock, so a transition never interleaves with a
 * poll cycle of the same pool.
 * <pre>
 *  pause: HEALTHY/DEGRADED -&gt; DRAINING (no new requests) -&gt; wait in-flight == 0 or drain timeout
 *         -&gt; docker stop {containerName} | POST /lifecycle/pause (best effort) -&gt; PAUSED, aiScore 0
 *         DOWN/CIRCUIT_OPEN -&gt; PAUSED directly (nothing to drain; the container is still stopped)
 *  wake:  PAUSED -&gt; docker start {containerName} (failure: stays PAUSED, 502) | POST /lifecycle/resume (best effort)
 *         -&gt; GET /health (containers: polled until 2xx or smartlb.docker.start-timeout)
 *         -&gt; 2xx: HEALTHY, aiScore 50 (routed at once) | failure: CIRCUIT_OPEN (recovery probes take over)
 * </pre>
 * Servers with a {@code containerName} use Docker (when {@code smartlb.docker.enabled}); all others, e.g. hosted
 * Render URLs, use the HTTP lifecycle hooks.
 */
@Slf4j
@Service
public class ServerLifecycleService {

    private static final long DRAIN_POLL_MS = 50;

    private final BackendServerRepository serverRepository;
    private final ScalingEventLogRepository logRepository;
    private final TrafficStatsService traffic;
    private final LifecycleClient lifecycle;
    private final DockerLifecycleClient docker;
    private final DockerProperties dockerProps;
    private final MetricSmoother smoother;
    private final AutoscalingProperties props;
    private final PollerProperties pollerProps;
    private final TransactionTemplate tx;

    public ServerLifecycleService(BackendServerRepository serverRepository, ScalingEventLogRepository logRepository,
                                  TrafficStatsService traffic, LifecycleClient lifecycle,
                                  DockerLifecycleClient docker, DockerProperties dockerProps, MetricSmoother smoother,
                                  AutoscalingProperties props, PollerProperties pollerProps,
                                  PlatformTransactionManager txManager) {
        this.serverRepository = serverRepository;
        this.logRepository = logRepository;
        this.traffic = traffic;
        this.lifecycle = lifecycle;
        this.docker = docker;
        this.dockerProps = dockerProps;
        this.smoother = smoother;
        this.props = props;
        this.pollerProps = pollerProps;
        this.tx = new TransactionTemplate(txManager);
    }

    private record Start(String name, String baseUrl, String healthEndpoint, String containerName, boolean drain) {

        /** Docker controls this server only if it names a container and Docker control is switched on. */
        boolean usesDocker(DockerLifecycleClient docker) {
            return containerName != null && docker.enabled();
        }
    }

    /**
     * Drains and pauses a server.
     *
     * @throws NotFoundException if it is not in this website's pool
     * @throws ConflictException if it is already draining/paused, or it is the last server that can take traffic
     */
    public BackendServerResponse pause(UUID websiteId, UUID serverId, ScalingContext ctx) {
        Start start = tx.execute(s -> {
            BackendServer b = load(websiteId, serverId);
            if (b.getStatus().isParked()) {
                throw new ConflictException("Server is already " + b.getStatus());
            }
            boolean routable = b.getStatus().isRoutable();
            if (routable && serverRepository.findAllByWebsiteIdOrderByServerNameAsc(websiteId).stream()
                    .noneMatch(o -> !o.getId().equals(serverId) && o.getStatus().isRoutable())) {
                throw new ConflictException("Cannot pause the last server that can take traffic");
            }
            b.setStatus(routable ? ServerStatus.DRAINING : ServerStatus.PAUSED);
            b.setAiScore(0.0);
            return new Start(b.getServerName(), b.getBaseUrl(), b.getHealthEndpoint(),
                    b.hasContainer() ? b.getContainerName() : null, routable);
        });

        if (start.drain()) {
            long deadline = System.nanoTime() + props.drainTimeout().toNanos();
            while (traffic.inFlight(websiteId, serverId) > 0 && System.nanoTime() < deadline) {
                sleep(DRAIN_POLL_MS);
            }
            int left = traffic.inFlight(websiteId, serverId);
            if (left > 0) {
                log.info("Drain timeout for {}: pausing with {} request(s) still in flight", start.name(), left);
            }
        }
        // Only now, with nothing in flight, is the process taken away.
        boolean viaDocker = start.usesDocker(docker);
        boolean acknowledged = viaDocker ? docker.stopContainer(start.containerName()) : lifecycle.pause(start.baseUrl());
        if (viaDocker && !acknowledged) {
            log.warn("{} is PAUSED in the gateway but its container {} could not be stopped", start.name(),
                    start.containerName());
        }

        BackendServerResponse result = tx.execute(s -> serverRepository.findById(serverId)
                .filter(b -> b.getBaseUrl().equals(start.baseUrl()))
                .map(b -> {
                    if (b.getStatus() == ServerStatus.DRAINING || b.getStatus() == ServerStatus.PAUSED) {
                        b.setStatus(ServerStatus.PAUSED);
                        b.setAiScore(0.0);
                        b.setConsecutiveFailures(0);
                    }
                    return BackendServerResponse.from(b, websiteId);
                })
                .orElse(null));
        smoother.forget(serverId);
        if (result == null) {
            throw new NotFoundException("Backend server not found");
        }
        record(websiteId, serverId, start.name(), ScalingEventLog.Action.SCALE_DOWN, result.status(), ctx);
        log.info("{} {} paused ({}; {})", ctx.trigger(), start.name(), ctx.reason(), hookOutcome(start, acknowledged));
        return result;
    }

    /**
     * Resumes a paused server and puts it back into rotation if its health check passes.
     *
     * @throws ConflictException if it is not paused
     */
    public BackendServerResponse wake(UUID websiteId, UUID serverId, ScalingContext ctx) {
        Start start = tx.execute(s -> {
            BackendServer b = load(websiteId, serverId);
            if (b.getStatus() != ServerStatus.PAUSED) {
                throw new ConflictException("Only a PAUSED server can be woken (it is " + b.getStatus() + ")");
            }
            return new Start(b.getServerName(), b.getBaseUrl(), b.getHealthEndpoint(),
                    b.hasContainer() ? b.getContainerName() : null, false);
        });

        boolean viaDocker = start.usesDocker(docker);
        boolean acknowledged;
        boolean healthy;
        if (viaDocker) {
            acknowledged = docker.startContainer(start.containerName());
            if (!acknowledged) { // nothing changed: still PAUSED, so the autoscaler can pick another server
                throw new ApiException(HttpStatus.BAD_GATEWAY,
                        "Could not start Docker container " + start.containerName() + " for " + start.name());
            }
            healthy = awaitHealthy(start);
        } else {
            acknowledged = lifecycle.resume(start.baseUrl());
            healthy = lifecycle.healthy(start.baseUrl(), start.healthEndpoint());
        }

        BackendServerResponse result = tx.execute(s -> serverRepository.findById(serverId)
                .filter(b -> b.getBaseUrl().equals(start.baseUrl()) && b.getStatus() == ServerStatus.PAUSED)
                .map(b -> {
                    b.setLastCheckedAt(Instant.now());
                    if (healthy) {
                        b.setStatus(ServerStatus.HEALTHY);
                        b.setAiScore(BackendServer.DEFAULT_AI_SCORE);
                        b.setConsecutiveFailures(0);
                    } else { // the circuit breaker's recovery probe brings it back once it answers
                        b.setStatus(ServerStatus.CIRCUIT_OPEN);
                        b.setAiScore(0.0);
                        b.setConsecutiveFailures(pollerProps.failureThreshold());
                    }
                    return BackendServerResponse.from(b, websiteId);
                })
                .orElse(null));
        smoother.forget(serverId);
        if (result == null) {
            throw new ConflictException("Server changed while it was being woken");
        }
        record(websiteId, serverId, start.name(), ScalingEventLog.Action.SCALE_UP, result.status(), ctx);
        if (healthy) {
            log.info("{} {} woken ({}; {})", ctx.trigger(), start.name(), ctx.reason(),
                    hookOutcome(start, acknowledged));
        } else {
            log.warn("{} {} woken but failed its health check: circuit OPEN until it recovers", ctx.trigger(),
                    start.name());
        }
        return result;
    }

    /** A freshly started container needs a moment to boot: poll its health endpoint until 2xx or the timeout. */
    private boolean awaitHealthy(Start start) {
        long deadline = System.nanoTime() + dockerProps.startTimeout().toNanos();
        long pollMs = Math.max(50, dockerProps.healthPollInterval().toMillis());
        while (true) {
            if (lifecycle.healthy(start.baseUrl(), start.healthEndpoint())) {
                return true;
            }
            if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted()) {
                log.warn("Container {} of {} did not pass {} within {}", start.containerName(), start.name(),
                        start.healthEndpoint(), dockerProps.startTimeout());
                return false;
            }
            sleep(pollMs);
        }
    }

    private String hookOutcome(Start start, boolean acknowledged) {
        if (start.usesDocker(docker)) {
            return "container " + start.containerName() + (acknowledged ? " ok" : " FAILED");
        }
        return "backend hook " + (acknowledged ? "acknowledged" : "not supported");
    }

    private BackendServer load(UUID websiteId, UUID serverId) {
        return serverRepository.findByIdForUpdate(serverId)
                .filter(b -> b.getWebsite().getId().equals(websiteId))
                .orElseThrow(() -> new NotFoundException("Backend server not found"));
    }

    private void record(UUID websiteId, UUID serverId, String name, ScalingEventLog.Action action,
                        ServerStatus resulting, ScalingContext ctx) {
        ScalingEventLog l = new ScalingEventLog();
        l.setWebsiteId(websiteId);
        l.setTimestamp(Instant.now());
        l.setAction(action);
        l.setTrigger(ctx.trigger());
        l.setServerId(serverId);
        l.setServerName(name);
        l.setResultingStatus(resulting);
        l.setCurrentSaturation(ctx.currentSaturation());
        l.setPredictedSaturation(ctx.predictedSaturation());
        l.setPredictedRps(ctx.predictedRps());
        l.setConfidence(ctx.confidence());
        l.setReason(truncate(ctx.reason(), 60));
        l.setExplanation(truncate(ctx.explanation(), 1000));
        l.setModelVersion(truncate(ctx.modelVersion(), 60));
        try {
            logRepository.save(l);
        } catch (RuntimeException e) {
            log.error("Could not store scaling event for {}", name, e);
        }
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static void sleep(long ms) {
        try {
            TimeUnit.MILLISECONDS.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
