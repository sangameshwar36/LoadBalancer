package com.smartlb.gateway.repository;

import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.ServerStatus;
import org.springframework.data.jpa.repository.EntityGraph;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface BackendServerRepository extends JpaRepository<BackendServer, UUID> {

    List<BackendServer> findAllByWebsiteIdOrderByServerNameAsc(UUID websiteId);

    List<BackendServer> findAllByWebsiteIdAndStatusIn(UUID websiteId, Collection<ServerStatus> statuses);

    /** Tenant-scoped lookup through the owning website. */
    Optional<BackendServer> findByIdAndWebsiteIdAndWebsiteCustomerId(UUID id, UUID websiteId, UUID customerId);

    long countByWebsiteId(UUID websiteId);

    boolean existsByWebsiteIdAndBaseUrl(UUID websiteId, String baseUrl);

    boolean existsByWebsiteIdAndBaseUrlAndIdNot(UUID websiteId, String baseUrl, UUID id);

    /** Every backend of every active website: the metric poller's work list. */
    @EntityGraph(attributePaths = "website")
    @Query("select b from BackendServer b where b.website.isActive = true")
    List<BackendServer> findAllOfActiveWebsites();

    @Query("select b.id from BackendServer b where b.website.isActive = true")
    List<UUID> findIdsOfActiveWebsites();

    /** Row-locked load for read-modify-write of the failure counter (reverse proxy passive health). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from BackendServer b where b.id = :id")
    Optional<BackendServer> findByIdForUpdate(@Param("id") UUID id);

    /** Platform admin: backend server totals per status across all tenants. */
    @Query("select b.status as status, count(b) as total from BackendServer b group by b.status")
    List<StatusCount> countByStatus();

    interface StatusCount {
        ServerStatus getStatus();

        Long getTotal();
    }
}
