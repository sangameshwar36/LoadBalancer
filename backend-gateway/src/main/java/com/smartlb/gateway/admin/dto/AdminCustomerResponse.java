package com.smartlb.gateway.admin.dto;

import com.smartlb.gateway.domain.Role;

import java.time.Instant;
import java.util.UUID;

/** One row of {@code GET /api/admin/customers}. Never includes the password hash. */
public record AdminCustomerResponse(
        UUID id,
        String name,
        String email,
        Role role,
        long websiteCount,
        long serverCount,
        long healthyServerCount,
        Instant createdAt) {
}
