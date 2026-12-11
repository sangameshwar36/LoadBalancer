package com.smartlb.gateway.server;

import com.smartlb.gateway.autoscaling.DockerLifecycleClient;
import com.smartlb.gateway.common.exception.ApiException;
import com.smartlb.gateway.common.exception.BadRequestException;
import com.smartlb.gateway.common.exception.ConflictException;
import com.smartlb.gateway.common.exception.NotFoundException;
import com.smartlb.gateway.common.util.UrlNormalizer;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.ServerMetricLogRepository;
import com.smartlb.gateway.security.BackendUrlPolicy;
import com.smartlb.gateway.security.CurrentCustomer;
import com.smartlb.gateway.server.dto.BackendServerResponse;
import com.smartlb.gateway.server.dto.CreateBackendServerRequest;
import com.smartlb.gateway.server.dto.UpdateBackendServerRequest;
import com.smartlb.gateway.website.WebsiteService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Backend pool CRUD. The website is always resolved through {@link WebsiteService#findOwned}, and servers are
 * looked up by (serverId, websiteId, customerId), so a foreign or mismatched id is a 404.
 */
@Service
@RequiredArgsConstructor
public class BackendServerService {

    /** Matches the 1-256 server limit of the POST /score contract (CONTRACTS.md §2). */
    public static final int MAX_SERVERS_PER_WEBSITE = 256;
    static final String DUPLICATE_URL = "baseUrl is already registered in this website's pool";

    private final BackendServerRepository serverRepository;
    private final ServerMetricLogRepository metricLogRepository;
    private final WebsiteService websiteService;
    private final CurrentCustomer currentCustomer;
    private final BackendUrlPolicy urlPolicy;
    private final DockerLifecycleClient docker;

    @Transactional
    public BackendServerResponse add(UUID websiteId, CreateBackendServerRequest req) {
        Website website = websiteService.findOwned(websiteId);

        if (serverRepository.countByWebsiteId(website.getId()) >= MAX_SERVERS_PER_WEBSITE) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "A website pool can hold at most " + MAX_SERVERS_PER_WEBSITE + " backend servers");
        }
        String baseUrl = UrlNormalizer.normalizeBaseUrl(req.baseUrl(), "baseUrl");
        urlPolicy.validate(baseUrl, "baseUrl"); // SSRF guard: 400 for metadata / disallowed private addresses
        if (serverRepository.existsByWebsiteIdAndBaseUrl(website.getId(), baseUrl)) {
            throw new ConflictException("baseUrl", DUPLICATE_URL);
        }

        BackendServer server = new BackendServer(req.serverName().trim(), baseUrl);
        server.setWebsite(website);
        server.setHealthEndpoint(UrlNormalizer.normalizePath(req.healthEndpoint(), "/health"));
        server.setMetricsEndpoint(UrlNormalizer.normalizePath(req.metricsEndpoint(), "/metrics"));
        server.setContainerName(containerName(req.containerName()));
        server.resetRuntimeState(); // HEALTHY, aiScore 50.0, 0 failures

        return BackendServerResponse.from(saveCheckingUrl(server), website.getId());
    }

    @Transactional(readOnly = true)
    public List<BackendServerResponse> list(UUID websiteId) {
        Website website = websiteService.findOwned(websiteId);
        return serverRepository.findAllByWebsiteIdOrderByServerNameAsc(website.getId()).stream()
                .map(b -> BackendServerResponse.from(b, website.getId()))
                .toList();
    }

    @Transactional(readOnly = true)
    public BackendServerResponse get(UUID websiteId, UUID serverId) {
        return BackendServerResponse.from(findOwned(websiteId, serverId), websiteId);
    }

    /**
     * Partial update. Changing {@code baseUrl} points the entry at a different machine, so its health state,
     * score and failure counter are reset.
     */
    @Transactional
    public BackendServerResponse update(UUID websiteId, UUID serverId, UpdateBackendServerRequest req) {
        BackendServer server = findOwned(websiteId, serverId);

        if (req.serverName() != null) {
            server.setServerName(req.serverName().trim());
        }
        if (req.baseUrl() != null) {
            String baseUrl = UrlNormalizer.normalizeBaseUrl(req.baseUrl(), "baseUrl");
            urlPolicy.validate(baseUrl, "baseUrl");
            if (!baseUrl.equals(server.getBaseUrl())) {
                if (serverRepository.existsByWebsiteIdAndBaseUrlAndIdNot(websiteId, baseUrl, serverId)) {
                    throw new ConflictException("baseUrl", DUPLICATE_URL);
                }
                server.setBaseUrl(baseUrl);
                server.resetRuntimeState();
            }
        }
        if (req.healthEndpoint() != null) {
            server.setHealthEndpoint(UrlNormalizer.normalizePath(req.healthEndpoint(), "/health"));
        }
        if (req.metricsEndpoint() != null) {
            server.setMetricsEndpoint(UrlNormalizer.normalizePath(req.metricsEndpoint(), "/metrics"));
        }
        if (req.containerName() != null) {
            server.setContainerName(containerName(req.containerName()));
        }

        return BackendServerResponse.from(saveCheckingUrl(server), websiteId);
    }

    @Transactional
    public void delete(UUID websiteId, UUID serverId) {
        BackendServer server = findOwned(websiteId, serverId);
        metricLogRepository.deleteAllByBackendServerId(server.getId());
        serverRepository.delete(server);
    }

    /**
     * Normalizes an optional container name: null/blank means "no container" (HTTP lifecycle hooks). Anything else
     * must pass the Docker policy, so a tenant can never point the autoscaler at an unrelated host container.
     */
    private String containerName(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String name = raw.trim();
        docker.nameViolation(name).ifPresent(v -> {
            throw new BadRequestException("containerName", v);
        });
        return name;
    }

    private BackendServer findOwned(UUID websiteId, UUID serverId) {
        return serverRepository.findByIdAndWebsiteIdAndWebsiteCustomerId(serverId, websiteId, currentCustomer.id())
                .orElseThrow(() -> new NotFoundException("Backend server not found"));
    }

    private BackendServer saveCheckingUrl(BackendServer server) {
        try {
            return serverRepository.saveAndFlush(server);
        } catch (DataIntegrityViolationException e) { // concurrent duplicate insert
            throw new ConflictException("baseUrl", DUPLICATE_URL);
        }
    }
}
