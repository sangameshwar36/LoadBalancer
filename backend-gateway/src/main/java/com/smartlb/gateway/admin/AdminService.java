package com.smartlb.gateway.admin;

import com.smartlb.gateway.admin.dto.AdminCustomerResponse;
import com.smartlb.gateway.admin.dto.AdminOverviewResponse;
import com.smartlb.gateway.admin.dto.AdminWebsiteResponse;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.Customer;
import com.smartlb.gateway.domain.Role;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.monitoring.MonitoringService;
import com.smartlb.gateway.monitoring.dto.ServerLatestMetrics;
import com.smartlb.gateway.proxy.TrafficStatsService;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.CustomerRepository;
import com.smartlb.gateway.repository.WebsiteRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Cross-tenant read models for platform administrators. Deliberately NOT scoped by {@code CurrentCustomer}:
 * access is restricted to the {@code ADMIN} role by {@code SecurityConfig} and {@link AdminController}.
 */
@Service
@RequiredArgsConstructor
public class AdminService {

    private final CustomerRepository customerRepository;
    private final WebsiteRepository websiteRepository;
    private final BackendServerRepository serverRepository;
    private final MonitoringService monitoringService;
    private final TrafficStatsService trafficStats;

    @Transactional(readOnly = true)
    public AdminOverviewResponse overview() {
        Map<ServerStatus, Long> byStatus = new EnumMap<>(ServerStatus.class);
        for (var row : serverRepository.countByStatus()) {
            byStatus.put(row.getStatus(), row.getTotal());
        }
        long healthy = byStatus.getOrDefault(ServerStatus.HEALTHY, 0L);
        long degraded = byStatus.getOrDefault(ServerStatus.DEGRADED, 0L);
        long down = byStatus.getOrDefault(ServerStatus.DOWN, 0L);
        long circuitOpen = byStatus.getOrDefault(ServerStatus.CIRCUIT_OPEN, 0L);
        long draining = byStatus.getOrDefault(ServerStatus.DRAINING, 0L);
        long paused = byStatus.getOrDefault(ServerStatus.PAUSED, 0L);
        long totalServers = healthy + degraded + down + circuitOpen + draining + paused;

        TrafficStatsService.PlatformTraffic t = trafficStats.totals();
        return new AdminOverviewResponse(
                customerRepository.countByRole(Role.CUSTOMER),
                customerRepository.countByRole(Role.ADMIN),
                websiteRepository.count(),
                websiteRepository.countByIsActiveTrue(),
                new AdminOverviewResponse.Servers(totalServers, healthy, degraded, down, circuitOpen,
                        degraded + down + circuitOpen, draining, paused),
                new AdminOverviewResponse.Traffic(t.since(), t.totalRequests(), t.acceptedRequests(),
                        t.successfulResponses(), t.failedResponses(), t.retriedRequests(), t.rejectedRateLimited()),
                Instant.now());
    }

    @Transactional(readOnly = true)
    public List<AdminWebsiteResponse> websites() {
        return websiteRepository.findAllWithOwnerAndServers().stream().map(this::toAdminWebsite).toList();
    }

    @Transactional(readOnly = true)
    public List<AdminCustomerResponse> customers() {
        Map<UUID, CustomerRepository.CustomerCounts> counts = customerRepository.countWebsitesAndServersPerCustomer()
                .stream()
                .collect(Collectors.toMap(CustomerRepository.CustomerCounts::getCustomerId, Function.identity()));
        return customerRepository.findAll(Sort.by("createdAt").ascending()).stream()
                .map(c -> toAdminCustomer(c, counts.get(c.getId())))
                .toList();
    }

    private AdminWebsiteResponse toAdminWebsite(Website w) {
        Customer owner = w.getCustomer();
        TrafficStatsService.WebsiteTraffic traffic = trafficStats.peek(w.getId());
        List<AdminWebsiteResponse.Server> servers = w.getBackendServers().stream()
                .sorted(Comparator.comparing(BackendServer::getServerName))
                .map(b -> toAdminServer(b, traffic))
                .toList();
        long healthy = servers.stream().filter(s -> s.status() == ServerStatus.HEALTHY).count();
        return new AdminWebsiteResponse(w.getId(), w.getName(), w.getDomainHost(), w.getRoutingStrategy(),
                w.getIsActive(), owner.getId(), owner.getName(), owner.getEmail(), servers.size(), healthy,
                traffic == null ? 0 : traffic.total(), servers, w.getCreatedAt());
    }

    private AdminWebsiteResponse.Server toAdminServer(BackendServer b, TrafficStatsService.WebsiteTraffic traffic) {
        ServerLatestMetrics live = monitoringService.latestFor(b);
        TrafficStatsService.ServerTraffic st = traffic == null ? null : traffic.peekServer(b.getId());
        return new AdminWebsiteResponse.Server(b.getId(), b.getServerName(), b.getBaseUrl(), b.getStatus(),
                b.getAiScore(), b.getConsecutiveFailures(), b.getLastCheckedAt(), st == null ? 0 : st.routed(),
                live.metricsSource(), live.metrics());
    }

    private static AdminCustomerResponse toAdminCustomer(Customer c, CustomerRepository.CustomerCounts n) {
        return new AdminCustomerResponse(c.getId(), c.getName(), c.getEmail(), c.getRole(),
                n == null ? 0 : nz(n.getWebsiteCount()), n == null ? 0 : nz(n.getServerCount()),
                n == null ? 0 : nz(n.getHealthyServerCount()), c.getCreatedAt());
    }

    private static long nz(Long v) {
        return v == null ? 0 : v;
    }
}
