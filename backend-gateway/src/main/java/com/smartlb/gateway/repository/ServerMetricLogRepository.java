package com.smartlb.gateway.repository;

import com.smartlb.gateway.domain.ServerMetricLog;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ServerMetricLogRepository extends JpaRepository<ServerMetricLog, Long> {

    Optional<ServerMetricLog> findFirstByBackendServerIdOrderByRecordedAtDesc(UUID backendServerId);

    List<ServerMetricLog> findByBackendServerIdOrderByRecordedAtDesc(UUID backendServerId, Pageable pageable);

    List<ServerMetricLog> findByBackendServerIdAndRecordedAtAfterOrderByRecordedAtAsc(UUID backendServerId, Instant since);

    /** Retention clean-up. */
    @Modifying
    @Query("delete from ServerMetricLog m where m.recordedAt < :cutoff")
    int deleteOlderThan(@Param("cutoff") Instant cutoff);
}
