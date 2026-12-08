package com.smartlb.gateway.auth.dto;

import com.smartlb.gateway.domain.Customer;
import com.smartlb.gateway.domain.Role;

import java.time.Instant;
import java.util.UUID;

/** Public customer profile. Never includes the password hash. */
public record CustomerResponse(UUID id, String name, String email, Role role, Instant createdAt, Instant updatedAt) {

    public static CustomerResponse from(Customer c) {
        return new CustomerResponse(c.getId(), c.getName(), c.getEmail(), c.getRole(),
                c.getCreatedAt(), c.getUpdatedAt());
    }
}
