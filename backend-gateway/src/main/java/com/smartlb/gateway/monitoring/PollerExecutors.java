package com.smartlb.gateway.monitoring;

import lombok.Getter;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded thread pools owned by the poller (kept out of the bean graph so they do not replace
 * Spring Boot's default task executor).
 * <ul>
 *   <li>{@code httpExecutor}: parallel {@code /health} + {@code /metrics} probes of one cycle</li>
 *   <li>{@code cycleExecutor}: website cycles (scheduled fan-out and request-count triggers). Full queue =
 *       {@link java.util.concurrent.RejectedExecutionException}; callers decide whether to drop or run inline.</li>
 * </ul>
 */
@Getter
@Component
public class PollerExecutors implements DisposableBean {

    private final ExecutorService httpExecutor;
    private final ExecutorService cycleExecutor;

    public PollerExecutors(PollerProperties props) {
        this.httpExecutor = pool("poll-http-", props.httpThreads(), 2000);
        this.cycleExecutor = pool("poll-cycle-", props.cycleThreads(), 200);
    }

    private static ExecutorService pool(String prefix, int threads, int queue) {
        AtomicInteger n = new AtomicInteger();
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, prefix + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        return new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue), tf, new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public void destroy() {
        httpExecutor.shutdownNow();
        cycleExecutor.shutdownNow();
    }
}
