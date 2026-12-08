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

    long countByBackendServerId(UUID backendServerId);

    /** Lowest mean latency the server reported since {@code since}: its unloaded service time (autoscaler). */
    @Query("select min(m.responseTimeMs) from ServerMetricLog m "
            + "where m.backendServer.id = :serverId and m.recordedAt >= :since and m.responseTimeMs > 0")
    Double findMinResponseTimeSince(@Param("serverId") UUID serverId, @Param("since") Instant since);

    /** Bulk delete before a backend server is removed (one statement, no entity loading). */
    @Modifying(flushAutomatically = true)
    @Query("delete from ServerMetricLog m where m.backendServer.id = :serverId")
    int deleteAllByBackendServerId(@Param("serverId") UUID serverId);

    /** Bulk delete before a website (and its whole pool) is removed. */
    @Modifying(flushAutomatically = true)
    @Query("delete from ServerMetricLog m where m.backendServer.id in "
            + "(select b.id from BackendServer b where b.website.id = :websiteId)")
    int deleteAllByWebsiteId(@Param("websiteId") UUID websiteId);

    /** Retention clean-up. */
    @Modifying
    @Query("delete from ServerMetricLog m where m.recordedAt < :cutoff")
    int deleteOlderThan(@Param("cutoff") Instant cutoff);
}
