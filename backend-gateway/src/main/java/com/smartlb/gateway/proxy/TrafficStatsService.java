package com.smartlb.gateway.proxy;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * In-memory, lock-free traffic counters per website and per backend, fed by the reverse proxy and read by
 * {@code GET /api/websites/{id}/traffic}. Counters live for the lifetime of the gateway process ({@link
 * WebsiteTraffic#since()}); they are cheap enough to update on every request without touching the database.
 */
@Component
public class TrafficStatsService {

    private final Map<UUID, WebsiteTraffic> websites = new ConcurrentHashMap<>();

    public WebsiteTraffic website(UUID websiteId) {
        return websites.computeIfAbsent(websiteId, k -> new WebsiteTraffic(Instant.now()));
    }

    /** Snapshot for reading; never creates counters. */
    public WebsiteTraffic peek(UUID websiteId) {
        return websites.get(websiteId);
    }

    /** Platform-wide totals over every website seen since start-up (includes websites deleted since). */
    public PlatformTraffic totals() {
        long total = 0, successful = 0, failed = 0, retried = 0, rejected = 0;
        Instant since = null;
        for (WebsiteTraffic t : websites.values()) {
            total += t.total();
            successful += t.successful();
            failed += t.failed();
            retried += t.retried();
            rejected += t.rejectedRateLimited();
            if (since == null || t.since().isBefore(since)) {
                since = t.since();
            }
        }
        return new PlatformTraffic(since, total, total - rejected, successful, failed, retried, rejected);
    }

    /** {@code totalRequests = acceptedRequests + rejectedRateLimited}. */
    public record PlatformTraffic(Instant since, long totalRequests, long acceptedRequests, long successfulResponses,
                                  long failedResponses, long retriedRequests, long rejectedRateLimited) {
    }

    /** Requests currently being forwarded to this server by this gateway (drain check). */
    public int inFlight(UUID websiteId, UUID serverId) {
        WebsiteTraffic w = websites.get(websiteId);
        ServerTraffic t = w == null ? null : w.peekServer(serverId);
        return t == null ? 0 : t.inFlight();
    }

    public void forget(UUID websiteId) {
        websites.remove(websiteId);
    }

    public static final class WebsiteTraffic {
        private final Instant since;
        /** Requests that matched this website's host (accepted + rate limited). */
        final LongAdder total = new LongAdder();
        /** Requests refused with 429 by the gateway's own rate limiter (never forwarded). */
        final LongAdder rejectedRateLimited = new LongAdder();
        /** Final answer to the client below 500 (accepted requests only). */
        final LongAdder successful = new LongAdder();
        /** Final answer 5xx: backend error after retry, no backend available, or gateway 502/504. */
        final LongAdder failed = new LongAdder();
        /** Requests whose first attempt failed and were retried on another server. */
        final LongAdder retried = new LongAdder();
        final Map<UUID, ServerTraffic> servers = new ConcurrentHashMap<>();

        WebsiteTraffic(Instant since) {
            this.since = since;
        }

        public Instant since() {
            return since;
        }

        public long total() {
            return total.sum();
        }

        public long successful() {
            return successful.sum();
        }

        public long failed() {
            return failed.sum();
        }

        public long retried() {
            return retried.sum();
        }

        public long rejectedRateLimited() {
            return rejectedRateLimited.sum();
        }

        /** Requests let through the rate limiter: the demand the backend pool actually had to serve. */
        public long accepted() {
            return Math.max(0, total() - rejectedRateLimited());
        }

        public ServerTraffic server(UUID serverId) {
            return servers.computeIfAbsent(serverId, k -> new ServerTraffic());
        }

        public ServerTraffic peekServer(UUID serverId) {
            return servers.get(serverId);
        }
    }

    public static final class ServerTraffic {
        /** Forward attempts sent to this server (a retried request counts once on each server tried). */
        final LongAdder routed = new LongAdder();
        /** Attempts that failed: connection error, timeout or 502/503/504. */
        final LongAdder failures = new LongAdder();
        /** Forwards started and not yet finished (response fully streamed, or failed). */
        final AtomicInteger inFlight = new AtomicInteger();

        public long routed() {
            return routed.sum();
        }

        public long failures() {
            return failures.sum();
        }

        public int inFlight() {
            return Math.max(0, inFlight.get());
        }
    }
}
