package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.repository.ServerMetricLogRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/** Deletes metric logs older than {@code smartlb.poller.retention} (default 24 h) so H2 stays compact. */
@Slf4j
@Component
@RequiredArgsConstructor
public class MetricRetentionJob {

    private final ServerMetricLogRepository metricLogRepository;
    private final PollerProperties props;

    @Transactional
    @Scheduled(fixedDelayString = "${smartlb.poller.retention-prune-interval-ms:600000}", initialDelay = 30_000)
    public int prune() {
        int deleted = metricLogRepository.deleteOlderThan(Instant.now().minus(props.retention()));
        if (deleted > 0) {
            log.info("Pruned {} metric log rows older than {}", deleted, props.retention());
        }
        return deleted;
    }
}
