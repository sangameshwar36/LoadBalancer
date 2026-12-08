package com.smartlb.gateway.repository;

import com.smartlb.gateway.domain.Website;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface WebsiteRepository extends JpaRepository<Website, UUID> {

    /** Tenant-scoped listing: a customer must only ever see their own websites. */
    List<Website> findAllByCustomerIdOrderByCreatedAtAsc(UUID customerId);

    /** Tenant-scoped lookup. Empty for unknown ids AND for other tenants' ids. */
    Optional<Website> findByIdAndCustomerId(UUID id, UUID customerId);

    boolean existsByDomainHostIgnoreCase(String domainHost);

    boolean existsByDomainHostIgnoreCaseAndIdNot(String domainHost, UUID id);

    /** Used by the reverse proxy to resolve an incoming Host header to an active site and its pool. */
    @EntityGraph(attributePaths = "backendServers")
    Optional<Website> findByDomainHostIgnoreCaseAndIsActiveTrue(String domainHost);

    /** Platform admin: every website of every tenant with its owner and pool, oldest first. */
    @Query("""
            select distinct w from Website w
            join fetch w.customer
            left join fetch w.backendServers
            order by w.createdAt asc
            """)
    List<Website> findAllWithOwnerAndServers();

    long countByIsActiveTrue();

    @Query("select w.id from Website w where w.isActive = true")
    List<UUID> findActiveWebsiteIds();

    /** Server totals per website for one customer, in a single query (avoids N+1 on the list endpoint). */
    @Query("""
            select b.website.id as websiteId,
                   count(b) as total,
                   sum(case when b.status = com.smartlb.gateway.domain.ServerStatus.HEALTHY then 1 else 0 end)
                       as healthy
            from BackendServer b
            where b.website.customer.id = :customerId
            group by b.website.id
            """)
    List<ServerCounts> countServersPerWebsite(@Param("customerId") UUID customerId);

    interface ServerCounts {
        UUID getWebsiteId();

        Long getTotal();

        Long getHealthy();
    }
}
