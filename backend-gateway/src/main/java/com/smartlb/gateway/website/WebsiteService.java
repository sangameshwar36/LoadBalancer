package com.smartlb.gateway.website;

import com.smartlb.gateway.common.exception.BadRequestException;
import com.smartlb.gateway.common.exception.ConflictException;
import com.smartlb.gateway.common.exception.NotFoundException;
import com.smartlb.gateway.common.util.HostNormalizer;
import com.smartlb.gateway.domain.Customer;
import com.smartlb.gateway.domain.RoutingStrategy;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.ratelimit.RateLimiterService;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.CustomerRepository;
import com.smartlb.gateway.repository.ScalingEventLogRepository;
import com.smartlb.gateway.repository.ServerMetricLogRepository;
import com.smartlb.gateway.repository.TrafficEventRepository;
import com.smartlb.gateway.repository.WebsiteRepository;
import com.smartlb.gateway.security.CurrentCustomer;
import com.smartlb.gateway.server.dto.BackendServerResponse;
import com.smartlb.gateway.website.dto.CreateWebsiteRequest;
import com.smartlb.gateway.website.dto.UpdateWebsiteRequest;
import com.smartlb.gateway.website.dto.WebsiteDetailResponse;
import com.smartlb.gateway.website.dto.WebsiteSummaryResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Website CRUD. Every method is scoped to the calling customer (from the SecurityContext);
 * another tenant's website is indistinguishable from a missing one (404).
 */
@Service
@RequiredArgsConstructor
public class WebsiteService {

    static final String DOMAIN_TAKEN = "domainHost is already registered";

    private final WebsiteRepository websiteRepository;
    private final BackendServerRepository backendServerRepository;
    private final ServerMetricLogRepository metricLogRepository;
    private final CustomerRepository customerRepository;
    private final CurrentCustomer currentCustomer;
    private final TrafficEventRepository trafficEventRepository;
    private final ScalingEventLogRepository scalingEventLogRepository;
    private final RateLimiterService rateLimiter;

    @Transactional
    public WebsiteDetailResponse create(CreateWebsiteRequest req) {
        UUID customerId = currentCustomer.id();
        String host = HostNormalizer.normalize(req.domainHost(), "domainHost");
        if (websiteRepository.existsByDomainHostIgnoreCase(host)) {
            throw new ConflictException("domainHost", DOMAIN_TAKEN);
        }

        Customer owner = customerRepository.getReferenceById(customerId);
        Website website = new Website(req.name().trim(), host);
        website.setCustomer(owner);
        website.setRoutingStrategy(req.routingStrategy() != null ? req.routingStrategy() : RoutingStrategy.AI_WEIGHTED);

        website = saveCheckingDomain(website);
        return WebsiteDetailResponse.from(website, List.of());
    }

    @Transactional(readOnly = true)
    public List<WebsiteSummaryResponse> list() {
        UUID customerId = currentCustomer.id();
        Map<UUID, WebsiteRepository.ServerCounts> counts = websiteRepository.countServersPerWebsite(customerId)
                .stream()
                .collect(Collectors.toMap(WebsiteRepository.ServerCounts::getWebsiteId, Function.identity()));

        return websiteRepository.findAllByCustomerIdOrderByCreatedAtAsc(customerId).stream()
                .map(w -> {
                    var c = counts.get(w.getId());
                    long total = c == null ? 0 : c.getTotal();
                    long healthy = c == null || c.getHealthy() == null ? 0 : c.getHealthy();
                    return WebsiteSummaryResponse.from(w, total, healthy);
                })
                .toList();
    }

    @Transactional(readOnly = true)
    public WebsiteDetailResponse get(UUID websiteId) {
        return toDetail(findOwned(websiteId));
    }

    @Transactional
    public WebsiteDetailResponse update(UUID websiteId, UpdateWebsiteRequest req) {
        Website website = findOwned(websiteId);

        if (req.name() != null) {
            website.setName(req.name().trim());
        }
        if (req.domainHost() != null) {
            String host = HostNormalizer.normalize(req.domainHost(), "domainHost");
            if (!host.equals(website.getDomainHost())
                    && websiteRepository.existsByDomainHostIgnoreCaseAndIdNot(host, website.getId())) {
                throw new ConflictException("domainHost", DOMAIN_TAKEN);
            }
            website.setDomainHost(host);
        }
        if (req.routingStrategy() != null) {
            website.setRoutingStrategy(req.routingStrategy());
        }
        if (req.isActive() != null) {
            website.setIsActive(req.isActive());
        }
        if (req.autoscalingEnabled() != null) {
            website.setAutoscalingEnabled(req.autoscalingEnabled());
        }
        if (req.minActiveServers() != null) {
            website.setMinActiveServers(req.minActiveServers());
        }
        if (req.maxActiveServers() != null) {
            website.setMaxActiveServers(req.maxActiveServers());
        }
        if (req.cooldownSeconds() != null) {
            website.setCooldownSeconds(req.cooldownSeconds());
        }
        if (req.requestsPerSecond() != null) {
            website.setRequestsPerSecond(zeroToNull(req.requestsPerSecond()));
        }
        if (req.burstCapacity() != null) {
            website.setBurstCapacity(zeroToNull(req.burstCapacity()));
        }
        if (req.perClientRequestsPerSecond() != null) {
            website.setPerClientRequestsPerSecond(zeroToNull(req.perClientRequestsPerSecond()));
        }
        if (req.perClientBurstCapacity() != null) {
            website.setPerClientBurstCapacity(zeroToNull(req.perClientBurstCapacity()));
        }
        checkBurst(website.getRequestsPerSecond(), website.getBurstCapacity(), "burstCapacity", "requestsPerSecond");
        checkBurst(website.getPerClientRequestsPerSecond(), website.getPerClientBurstCapacity(),
                "perClientBurstCapacity", "perClientRequestsPerSecond");
        if (website.getMinActiveServers() > website.getMaxActiveServers()) {
            throw new BadRequestException(req.minActiveServers() != null ? "minActiveServers" : "maxActiveServers",
                    "minActiveServers must not exceed maxActiveServers");
        }

        return toDetail(saveCheckingDomain(website));
    }

    /** Deletes the website, its backend servers (JPA cascade), metric logs, traffic events and scaling logs. */
    @Transactional
    public void delete(UUID websiteId) {
        Website website = findOwned(websiteId);
        metricLogRepository.deleteAllByWebsiteId(website.getId());
        trafficEventRepository.deleteAllByWebsiteId(website.getId());
        scalingEventLogRepository.deleteAllByWebsiteId(website.getId());
        websiteRepository.delete(website);
        rateLimiter.forget(website.getId());
    }

    private static Integer zeroToNull(int v) {
        return v == 0 ? null : v;
    }

    /** A bucket smaller than its refill rate could never hold a full second's worth of requests. */
    private static void checkBurst(Integer rate, Integer burst, String burstField, String rateField) {
        if (rate != null && burst != null && burst < rate) {
            throw new BadRequestException(burstField, burstField + " must be at least " + rateField + " (" + rate + ")");
        }
    }

    /**
     * Tenant-scoped lookup shared with {@code BackendServerService}.
     *
     * @throws NotFoundException if the website does not exist or belongs to another customer
     */
    @Transactional(readOnly = true)
    public Website findOwned(UUID websiteId) {
        return websiteRepository.findByIdAndCustomerId(websiteId, currentCustomer.id())
                .orElseThrow(() -> new NotFoundException("Website not found"));
    }

    private WebsiteDetailResponse toDetail(Website website) {
        List<BackendServerResponse> servers = backendServerRepository
                .findAllByWebsiteIdOrderByServerNameAsc(website.getId()).stream()
                .map(b -> BackendServerResponse.from(b, website.getId()))
                .toList();
        return WebsiteDetailResponse.from(website, servers);
    }

    /** The DB unique constraint is the final word if two requests race for the same host. */
    private Website saveCheckingDomain(Website website) {
        try {
            return websiteRepository.saveAndFlush(website);
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("domainHost", DOMAIN_TAKEN);
        }
    }
}
