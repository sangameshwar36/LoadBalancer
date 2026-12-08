package com.smartlb.gateway.autoscaling;

import com.smartlb.gateway.autoscaling.dto.AutoscalingStatusResponse;
import com.smartlb.gateway.autoscaling.dto.ScalingEventResponse;
import com.smartlb.gateway.autoscaling.dto.TrafficEventRequest;
import com.smartlb.gateway.autoscaling.dto.TrafficEventResponse;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.monitoring.MetricCollectionCoordinator;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.ScalingEventLogRepository;
import com.smartlb.gateway.server.dto.BackendServerResponse;
import com.smartlb.gateway.website.WebsiteService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** AI autoscaling management API (CONTRACTS.md §8). Every endpoint is tenant-scoped (another customer's id: 404). */
@RestController
@RequestMapping("/api/websites/{websiteId}")
@RequiredArgsConstructor
public class AutoscalingController {

    private final WebsiteService websiteService;
    private final AutoscalingService autoscaling;
    private final ServerLifecycleService lifecycle;
    private final TrafficEventService events;
    private final MetricCollectionCoordinator coordinator;
    private final BackendServerRepository serverRepository;
    private final ScalingEventLogRepository logRepository;

    @GetMapping("/autoscaling")
    @Transactional(readOnly = true)
    public AutoscalingStatusResponse status(@PathVariable UUID websiteId) {
        Website w = websiteService.findOwned(websiteId);
        List<BackendServer> pool = serverRepository.findAllByWebsiteIdOrderByServerNameAsc(websiteId);
        int active = (int) pool.stream().filter(b -> b.getStatus().isRoutable()).count();
        int draining = (int) pool.stream().filter(b -> b.getStatus() == ServerStatus.DRAINING).count();
        int paused = (int) pool.stream().filter(b -> b.getStatus() == ServerStatus.PAUSED).count();
        Instant lastAction = autoscaling.lastActionAt(websiteId).orElse(null);
        long remaining = lastAction == null ? 0 : Math.max(0,
                Duration.between(Instant.now(), lastAction.plusSeconds(w.getCooldownSeconds())).toSeconds());
        return new AutoscalingStatusResponse(websiteId, w.isAutoscalingEnabled(), w.getMinActiveServers(),
                w.getMaxActiveServers(), w.getCooldownSeconds(), active, draining, paused,
                pool.size() - active - draining - paused, lastAction, remaining, autoscaling.rpsHistory(websiteId),
                w.isAutoscalingEnabled() ? autoscaling.lastDecision(websiteId).orElse(null) : null);
    }

    @GetMapping("/scaling-events")
    public List<ScalingEventResponse> scalingEvents(@PathVariable UUID websiteId,
                                                    @RequestParam(defaultValue = "50") int limit) {
        websiteService.findOwned(websiteId);
        int size = Math.max(1, Math.min(limit, 500));
        return logRepository.findByWebsiteIdOrderByTimestampDescIdDesc(websiteId, PageRequest.of(0, size)).stream()
                .map(ScalingEventResponse::from)
                .toList();
    }

    @PostMapping("/servers/{serverId}/pause")
    public BackendServerResponse pause(@PathVariable UUID websiteId, @PathVariable UUID serverId) {
        websiteService.findOwned(websiteId);
        BackendServerResponse r = coordinator.runExclusive(websiteId, () -> lifecycle.pause(websiteId, serverId,
                ScalingContext.manual("MANUAL_PAUSE", "Paused from the dashboard.")));
        autoscaling.noteManualAction(websiteId);
        return r;
    }

    @PostMapping("/servers/{serverId}/wake")
    public BackendServerResponse wake(@PathVariable UUID websiteId, @PathVariable UUID serverId) {
        websiteService.findOwned(websiteId);
        BackendServerResponse r = coordinator.runExclusive(websiteId, () -> lifecycle.wake(websiteId, serverId,
                ScalingContext.manual("MANUAL_WAKE", "Woken from the dashboard.")));
        autoscaling.noteManualAction(websiteId);
        return r;
    }

    @PostMapping("/traffic-events")
    public ResponseEntity<TrafficEventResponse> createEvent(@PathVariable UUID websiteId,
                                                            @Valid @RequestBody TrafficEventRequest request) {
        TrafficEventResponse body = events.create(websiteId, request);
        return ResponseEntity.status(201).body(body);
    }

    @GetMapping("/traffic-events")
    public List<TrafficEventResponse> listEvents(@PathVariable UUID websiteId) {
        return events.list(websiteId);
    }

    @DeleteMapping("/traffic-events/{eventId}")
    public ResponseEntity<Void> deleteEvent(@PathVariable UUID websiteId, @PathVariable UUID eventId) {
        events.delete(websiteId, eventId);
        return ResponseEntity.noContent().build();
    }
}
