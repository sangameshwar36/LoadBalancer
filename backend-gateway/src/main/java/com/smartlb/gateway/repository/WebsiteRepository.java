package com.smartlb.gateway.repository;

import com.smartlb.gateway.domain.Website;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface WebsiteRepository extends JpaRepository<Website, UUID> {

    /** Tenant-scoped listing: a customer must only ever see their own websites. */
    List<Website> findAllByCustomerIdOrderByCreatedAtAsc(UUID customerId);

    /** Tenant-scoped lookup. */
    Optional<Website> findByIdAndCustomerId(UUID id, UUID customerId);

    boolean existsByDomainHostIgnoreCase(String domainHost);

    /** Used by the reverse proxy to resolve an incoming Host header to an active site and its pool. */
    @EntityGraph(attributePaths = "backendServers")
    Optional<Website> findByDomainHostIgnoreCaseAndIsActiveTrue(String domainHost);
}
