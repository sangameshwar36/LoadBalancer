package com.smartlb.gateway.repository;

import com.smartlb.gateway.domain.ScalingEventLog;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface ScalingEventLogRepository extends JpaRepository<ScalingEventLog, Long> {

    List<ScalingEventLog> findByWebsiteIdOrderByTimestampDescIdDesc(UUID websiteId, Pageable pageable);

    @Modifying(flushAutomatically = true)
    @Query("delete from ScalingEventLog l where l.websiteId = :websiteId")
    int deleteAllByWebsiteId(@Param("websiteId") UUID websiteId);

    @Modifying
    @Query("delete from ScalingEventLog l where l.timestamp < :cutoff")
    int deleteOlderThan(@Param("cutoff") Instant cutoff);
}
