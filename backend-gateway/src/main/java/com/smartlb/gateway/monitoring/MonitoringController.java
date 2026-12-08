package com.smartlb.gateway.monitoring;

import com.smartlb.gateway.monitoring.dto.PollNowResponse;
import com.smartlb.gateway.monitoring.dto.WebsiteLatestMetricsResponse;
import com.smartlb.gateway.monitoring.dto.WebsiteMetricHistoryResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/websites/{websiteId}")
@RequiredArgsConstructor
public class MonitoringController {

    private final MonitoringService monitoringService;

    @GetMapping("/metrics/latest")
    public WebsiteLatestMetricsResponse latest(@PathVariable UUID websiteId) {
        return monitoringService.latest(websiteId);
    }

    @GetMapping("/metrics/history")
    public WebsiteMetricHistoryResponse history(@PathVariable UUID websiteId,
                                                @RequestParam(defaultValue = "50") int limit) {
        return monitoringService.history(websiteId, limit);
    }

    @PostMapping("/poll-now")
    public PollNowResponse pollNow(@PathVariable UUID websiteId) {
        return monitoringService.pollNow(websiteId);
    }
}
