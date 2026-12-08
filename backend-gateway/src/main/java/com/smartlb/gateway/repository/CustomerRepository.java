package com.smartlb.gateway.repository;

import com.smartlb.gateway.domain.Customer;
import com.smartlb.gateway.domain.Role;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CustomerRepository extends JpaRepository<Customer, UUID> {

    Optional<Customer> findByEmailIgnoreCase(String email);

    boolean existsByEmailIgnoreCase(String email);

    long countByRole(Role role);

    /** Platform admin: every account with its website and backend server counts, in one query. */
    @Query("""
            select c.id as customerId,
                   count(distinct w.id) as websiteCount,
                   count(b.id) as serverCount,
                   sum(case when b.status = com.smartlb.gateway.domain.ServerStatus.HEALTHY then 1 else 0 end)
                       as healthyServerCount
            from Customer c
            left join c.websites w
            left join w.backendServers b
            group by c.id
            """)
    List<CustomerCounts> countWebsitesAndServersPerCustomer();

    interface CustomerCounts {
        UUID getCustomerId();

        Long getWebsiteCount();

        Long getServerCount();

        Long getHealthyServerCount();
    }
}
