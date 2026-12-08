package com.smartlb.gateway.security;

import com.smartlb.gateway.domain.Customer;
import com.smartlb.gateway.domain.Role;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Immutable, detached view of an authenticated {@link Customer}; safe to keep in the SecurityContext.
 * Controllers obtain it via {@code @AuthenticationPrincipal CustomerPrincipal}.
 */
public record CustomerPrincipal(UUID id, String email, String name, Role role, String passwordHash)
        implements UserDetails {

    public static CustomerPrincipal from(Customer c) {
        return new CustomerPrincipal(c.getId(), c.getEmail(), c.getName(), c.getRole(), c.getPasswordHash());
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + role.name()));
    }

    @Override
    public String getPassword() {
        return passwordHash;
    }

    @Override
    public String getUsername() {
        return email;
    }

    @Override
    public String toString() {
        return "CustomerPrincipal[id=" + id + ", email=" + email + ", role=" + role + "]";
    }
}
