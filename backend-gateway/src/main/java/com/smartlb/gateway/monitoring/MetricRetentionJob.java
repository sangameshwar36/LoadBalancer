package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.autoscaling.AutoscalingProperties;
import com.smartlb.gateway.repository.ScalingEventLogRepository;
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
    private final ScalingEventLogRepository scalingLogRepository;
    private final AutoscalingProperties autoscalingProps;

    @Transactional
    @Scheduled(fixedDelayString = "${smartlb.poller.retention-prune-interval-ms:600000}", initialDelay = 30_000)
    public int prune() {
        int deleted = metricLogRepository.deleteOlderThan(Instant.now().minus(props.retention()));
        if (deleted > 0) {
            log.info("Pruned {} metric log rows older than {}", deleted, props.retention());
        }
        int scaling = scalingLogRepository.deleteOlderThan(Instant.now().minus(autoscalingProps.logRetention()));
        if (scaling > 0) {
            log.info("Pruned {} scaling event rows older than {}", scaling, autoscalingProps.logRetention());
        }
        return deleted;
    }
}
