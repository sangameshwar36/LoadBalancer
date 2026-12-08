package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.common.exception.BadRequestException;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.monitoring.dto.MetricValues;
import com.smartlb.gateway.monitoring.dto.PollNowResponse;
import com.smartlb.gateway.monitoring.dto.ServerLatestMetrics;
import com.smartlb.gateway.monitoring.dto.WebsiteLatestMetricsResponse;
import com.smartlb.gateway.monitoring.dto.WebsiteMetricHistoryResponse;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.ServerMetricLogRepository;
import com.smartlb.gateway.website.WebsiteService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/** Tenant-scoped read models for the dashboard; every method resolves the website through its owner first. */
@Service
@RequiredArgsConstructor
public class MonitoringService {

    public static final int MAX_HISTORY_LIMIT = 500;

    private final WebsiteService websiteService;
    private final BackendServerRepository serverRepository;
    private final ServerMetricLogRepository metricLogRepository;
    private final MetricSmoother smoother;
    private final MetricCollectionCoordinator coordinator;

    @Transactional(readOnly = true)
    public WebsiteLatestMetricsResponse latest(UUID websiteId) {
        Website website = websiteService.findOwned(websiteId);
        List<ServerLatestMetrics> servers = serverRepository.findAllByWebsiteIdOrderByServerNameAsc(website.getId())
                .stream().map(this::latestFor).toList();
        return new WebsiteLatestMetricsResponse(website.getId(), website.getDomainHost(),
                website.getRoutingStrategy(), servers);
    }

    @Transactional(readOnly = true)
    public WebsiteMetricHistoryResponse history(UUID websiteId, int limit) {
        if (limit < 1 || limit > MAX_HISTORY_LIMIT) {
            throw new BadRequestException("limit", "must be between 1 and " + MAX_HISTORY_LIMIT);
        }
        Website website = websiteService.findOwned(websiteId);
        List<WebsiteMetricHistoryResponse.ServerHistory> servers = serverRepository
                .findAllByWebsiteIdOrderByServerNameAsc(website.getId()).stream()
                .map(b -> {
                    List<MetricValues> samples = new ArrayList<>(metricLogRepository
                            .findByBackendServerIdOrderByRecordedAtDesc(b.getId(), PageRequest.of(0, limit))
                            .stream().map(MetricValues::from).toList());
                    Collections.reverse(samples); // oldest first for charting
                    return new WebsiteMetricHistoryResponse.ServerHistory(b.getId(), b.getServerName(), samples);
                })
                .toList();
        return new WebsiteMetricHistoryResponse(website.getId(), limit, servers);
    }

    /** Not transactional: the cycle manages its own short transactions around the HTTP calls. */
    public PollNowResponse pollNow(UUID websiteId) {
        UUID ownedId = websiteService.findOwned(websiteId).getId(); // 404 for other tenants before any I/O
        PollCycleResult cycle = coordinator.pollNow(ownedId);
        return new PollNowResponse(cycle, latest(ownedId));
    }

    /**
     * Live view of one backend: EMA-smoothed metrics if the poller has them, else the last stored sample.
     * Not tenant-checked; callers must already have authorized access to {@code b}.
     */
    public ServerLatestMetrics latestFor(BackendServer b) {
        String source = null;
        MetricValues metrics = null;
        var smoothed = smoother.get(b.getId(), b.getBaseUrl());
        if (smoothed.isPresent()) {
            source = "SMOOTHED";
            metrics = MetricValues.from(smoothed.get());
        } else {
            var lastLog = metricLogRepository.findFirstByBackendServerIdOrderByRecordedAtDesc(b.getId());
            if (lastLog.isPresent()) {
                source = "RAW";
                metrics = MetricValues.from(lastLog.get());
            }
        }
        return new ServerLatestMetrics(b.getId(), b.getServerName(), b.getBaseUrl(), b.getStatus(), b.getAiScore(),
                b.getConsecutiveFailures(), b.getLastCheckedAt(), source, metrics);
    }
}
