package com.smartlb.gateway.proxy;

import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.proxy.dto.WebsiteTrafficResponse;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.website.WebsiteService;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class TrafficController {

    private final WebsiteService websiteService;
    private final BackendServerRepository serverRepository;
    private final TrafficStatsService traffic;

    /** Tenant-scoped: another customer's website id is 404, like the rest of {@code /api/websites}. */
    @GetMapping("/api/websites/{websiteId}/traffic")
    @Transactional(readOnly = true)
    public WebsiteTrafficResponse traffic(@PathVariable UUID websiteId) {
        Website website = websiteService.findOwned(websiteId);
        List<BackendServer> servers = serverRepository.findAllByWebsiteIdOrderByServerNameAsc(website.getId());
        TrafficStatsService.WebsiteTraffic stats = traffic.peek(website.getId());

        long[] routed = new long[servers.size()];
        long[] failures = new long[servers.size()];
        long totalRouted = 0;
        for (int i = 0; i < servers.size(); i++) {
            var s = stats == null ? null : stats.peekServer(servers.get(i).getId());
            routed[i] = s == null ? 0 : s.routed();
            failures[i] = s == null ? 0 : s.failures();
            totalRouted += routed[i];
        }

        final long sum = totalRouted;
        List<WebsiteTrafficResponse.ServerTraffic> rows = new java.util.ArrayList<>();
        for (int i = 0; i < servers.size(); i++) {
            BackendServer b = servers.get(i);
            double pct = sum == 0 ? 0.0 : Math.round(routed[i] * 10000.0 / sum) / 100.0;
            rows.add(new WebsiteTrafficResponse.ServerTraffic(b.getId(), b.getServerName(), b.getStatus(),
                    b.getAiScore(), routed[i], failures[i], pct));
        }

        return new WebsiteTrafficResponse(website.getId(), website.getName(), website.getDomainHost(),
                website.getRoutingStrategy(), stats == null ? null : stats.since(),
                stats == null ? 0 : stats.total(), stats == null ? 0 : stats.accepted(),
                stats == null ? 0 : stats.successful(), stats == null ? 0 : stats.failed(),
                stats == null ? 0 : stats.retried(), stats == null ? 0 : stats.rejectedRateLimited(), sum, rows);
    }
}
