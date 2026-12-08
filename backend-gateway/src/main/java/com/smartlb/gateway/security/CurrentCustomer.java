package com.smartlb.gateway.security;

import com.smartlb.gateway.common.exception.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Single entry point for "who is calling?". Services take the tenant id from here,
 * never from request bodies or path parameters.
 */
@Component
public class CurrentCustomer {

    public CustomerPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof CustomerPrincipal p) {
            return p;
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, "Authentication required");
    }

    public UUID id() {
        return principal().id();
    }
}
