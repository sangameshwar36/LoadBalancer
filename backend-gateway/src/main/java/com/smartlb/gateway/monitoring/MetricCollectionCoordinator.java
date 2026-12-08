package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.common.exception.ApiException;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.WebsiteRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Hybrid trigger for poll + rescore cycles. A website's pool is refreshed when either happens first:
 * <ul>
 *   <li><b>time</b>: the scheduled tick (fixed delay {@code smartlb.poller.interval-ms}, default 5 000 ms), or</li>
 *   <li><b>traffic</b>: {@code smartlb.poller.request-threshold} (default 100) requests routed to it, reported by
 *       the reverse proxy through {@link #recordRoutedRequest(UUID)}.</li>
 * </ul>
 * Every cycle start resets the website's request counter. Cycles of one website never overlap
 * (per-website lock); request-triggered cycles are additionally debounced by
 * {@code smartlb.poller.min-request-trigger-gap} so heavy traffic cannot hammer the backends.
 */
@Slf4j
@Component
public class MetricCollectionCoordinator {

    private static final long MANUAL_LOCK_WAIT_SECONDS = 30;

    private final ServerPollerService poller;
    private final WebsiteRepository websiteRepository;
    private final BackendServerRepository serverRepository;
    private final MetricSmoother smoother;
    private final PollerExecutors executors;
    private final PollerProperties props;

    private final Map<UUID, AtomicInteger> requestCounters = new ConcurrentHashMap<>();
    private final Map<UUID, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastCycleStartNanos = new ConcurrentHashMap<>();

    public MetricCollectionCoordinator(ServerPollerService poller, WebsiteRepository websiteRepository,
                                       BackendServerRepository serverRepository, MetricSmoother smoother,
                                       PollerExecutors executors, PollerProperties props) {
        this.poller = poller;
        this.websiteRepository = websiteRepository;
        this.serverRepository = serverRepository;
        this.smoother = smoother;
        this.executors = executors;
        this.props = props;
    }

    // ------------------------------------------------------------------ time trigger

    /** Refreshes every active website, in parallel; returns when all cycles have finished. */
    @Scheduled(fixedDelayString = "${smartlb.poller.interval-ms:5000}",
            initialDelayString = "${smartlb.poller.interval-ms:5000}")
    public void scheduledTick() {
        List<UUID> websiteIds;
        try {
            websiteIds = websiteRepository.findActiveWebsiteIds();
            smoother.retainOnly(new HashSet<>(serverRepository.findIdsOfActiveWebsites()));
        } catch (RuntimeException e) {
            log.error("Scheduled poll tick could not load websites", e);
            return;
        }
        requestCounters.keySet().retainAll(new HashSet<>(websiteIds));

        List<CompletableFuture<?>> running = new ArrayList<>();
        for (UUID id : websiteIds) {
            try {
                running.add(CompletableFuture.runAsync(() -> runCycle(id, PollTrigger.SCHEDULED, false),
                        executors.getCycleExecutor()));
            } catch (RejectedExecutionException e) {
                runCycle(id, PollTrigger.SCHEDULED, false); // never skip a scheduled refresh
            }
        }
        CompletableFuture.allOf(running.toArray(CompletableFuture[]::new)).join();
    }

    // ------------------------------------------------------------------ request-count trigger

    /**
     * Hook for the reverse proxy: call once per request routed to {@code websiteId}. Lock-free and
     * non-blocking; the cycle (if any) runs on a poller thread.
     */
    public void recordRoutedRequest(UUID websiteId) {
        AtomicInteger counter = requestCounters.computeIfAbsent(websiteId, k -> new AtomicInteger());
        int n = counter.incrementAndGet();
        // Exactly one thread wins the CAS for a given crossing of the threshold.
        if (n >= props.requestThreshold() && counter.compareAndSet(n, 0)) {
            triggerAsync(websiteId);
        }
    }

    /** Current routed-request count since the website's last cycle (for tests and diagnostics). */
    public int pendingRequestCount(UUID websiteId) {
        AtomicInteger c = requestCounters.get(websiteId);
        return c == null ? 0 : c.get();
    }

    private void triggerAsync(UUID websiteId) {
        Long last = lastCycleStartNanos.get(websiteId);
        if (last != null && System.nanoTime() - last < props.minRequestTriggerGap().toNanos()) {
            return; // refreshed very recently
        }
        try {
            executors.getCycleExecutor().execute(() -> runCycle(websiteId, PollTrigger.REQUEST_THRESHOLD, false));
        } catch (RejectedExecutionException e) {
            log.debug("Poller busy; dropped request-threshold cycle for website {}", websiteId);
        }
    }

    // ------------------------------------------------------------------ manual trigger

    /** Runs a cycle now, waiting for a cycle already in progress to finish first. */
    public PollCycleResult pollNow(UUID websiteId) {
        return runCycle(websiteId, PollTrigger.MANUAL, true).orElseThrow(() -> new ApiException(
                HttpStatus.CONFLICT, "A poll cycle for this website is still running; try again shortly"));
    }

    /**
     * Runs {@code action} holding the website's cycle lock (waiting for a running cycle), so it never interleaves
     * with a poll cycle or autoscaling decision of the same pool. Used by manual pause / wake.
     */
    public <T> T runExclusive(UUID websiteId, Supplier<T> action) {
        ReentrantLock lock = locks.computeIfAbsent(websiteId, k -> new ReentrantLock());
        boolean acquired;
        try {
            acquired = lock.tryLock(MANUAL_LOCK_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            throw new ApiException(HttpStatus.CONFLICT, "A poll cycle for this website is still running; try again shortly");
        }
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ cycle execution

    private Optional<PollCycleResult> runCycle(UUID websiteId, PollTrigger trigger, boolean wait) {
        ReentrantLock lock = locks.computeIfAbsent(websiteId, k -> new ReentrantLock());
        boolean acquired;
        try {
            acquired = wait ? lock.tryLock(MANUAL_LOCK_WAIT_SECONDS, TimeUnit.SECONDS) : lock.tryLock();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        if (!acquired) {
            return Optional.empty(); // a cycle for this website is already running
        }
        try {
            lastCycleStartNanos.put(websiteId, System.nanoTime());
            requestCounters.computeIfAbsent(websiteId, k -> new AtomicInteger()).set(0);
            return Optional.of(poller.pollWebsite(websiteId, trigger));
        } catch (RuntimeException e) {
            log.error("{} poll cycle failed for website {}", trigger, websiteId, e);
            if (wait) {
                throw e;
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }
}
