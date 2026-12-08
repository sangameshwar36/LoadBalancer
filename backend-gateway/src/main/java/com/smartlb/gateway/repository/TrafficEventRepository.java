package com.smartlb.gateway.repository;

import com.smartlb.gateway.domain.TrafficEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TrafficEventRepository extends JpaRepository<TrafficEvent, UUID> {

    List<TrafficEvent> findAllByWebsiteIdOrderByStartTimeAsc(UUID websiteId);

    /** Events that have not ended yet (the autoscaler's input). */
    List<TrafficEvent> findAllByWebsiteIdAndEndTimeAfterOrderByStartTimeAsc(UUID websiteId, Instant now);

    Optional<TrafficEvent> findByIdAndWebsiteId(UUID id, UUID websiteId);

    long countByWebsiteId(UUID websiteId);

    @Modifying(flushAutomatically = true)
    @Query("delete from TrafficEvent e where e.website.id = :websiteId")
    int deleteAllByWebsiteId(@Param("websiteId") UUID websiteId);
}
