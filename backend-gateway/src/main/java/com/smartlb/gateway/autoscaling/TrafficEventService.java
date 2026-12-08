package com.smartlb.gateway.autoscaling;

import com.smartlb.gateway.autoscaling.dto.TrafficEventRequest;
import com.smartlb.gateway.autoscaling.dto.TrafficEventResponse;
import com.smartlb.gateway.common.exception.BadRequestException;
import com.smartlb.gateway.common.exception.NotFoundException;
import com.smartlb.gateway.domain.TrafficEvent;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.repository.TrafficEventRepository;
import com.smartlb.gateway.website.WebsiteService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Scheduled high-traffic windows, tenant-scoped through {@link WebsiteService#findOwned}. */
@Service
@RequiredArgsConstructor
public class TrafficEventService {

    static final int MAX_EVENTS_PER_WEBSITE = 100;

    private final TrafficEventRepository repository;
    private final WebsiteService websiteService;

    @Transactional
    public TrafficEventResponse create(UUID websiteId, TrafficEventRequest req) {
        Website website = websiteService.findOwned(websiteId);
        Instant now = Instant.now();
        if (!req.endTime().isAfter(req.startTime())) {
            throw new BadRequestException("endTime", "must be after startTime");
        }
        if (!req.endTime().isAfter(now)) {
            throw new BadRequestException("endTime", "must be in the future");
        }
        if (repository.countByWebsiteId(websiteId) >= MAX_EVENTS_PER_WEBSITE) {
            throw new BadRequestException("eventName", "at most " + MAX_EVENTS_PER_WEBSITE + " events per website");
        }
        TrafficEvent e = new TrafficEvent();
        e.setWebsite(website);
        e.setEventName(req.eventName().trim());
        e.setStartTime(req.startTime());
        e.setEndTime(req.endTime());
        e.setPreWarmMinutes(req.preWarmMinutes() != null ? req.preWarmMinutes() : 15);
        e.setTargetMinServers(req.targetMinServers() != null ? req.targetMinServers() : 1);
        e.setExpectedTrafficMultiplier(req.expectedTrafficMultiplier() != null ? req.expectedTrafficMultiplier() : 1.0);
        return TrafficEventResponse.from(repository.saveAndFlush(e), websiteId, now);
    }

    @Transactional(readOnly = true)
    public List<TrafficEventResponse> list(UUID websiteId) {
        websiteService.findOwned(websiteId);
        Instant now = Instant.now();
        return repository.findAllByWebsiteIdOrderByStartTimeAsc(websiteId).stream()
                .map(e -> TrafficEventResponse.from(e, websiteId, now))
                .toList();
    }

    @Transactional
    public void delete(UUID websiteId, UUID eventId) {
        websiteService.findOwned(websiteId);
        TrafficEvent e = repository.findByIdAndWebsiteId(eventId, websiteId)
                .orElseThrow(() -> new NotFoundException("Traffic event not found"));
        repository.delete(e);
    }
}
