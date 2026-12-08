package com.smartlb.gateway.auth.dto;

import java.time.Instant;

/** Returned by register and login. Send {@code accessToken} as {@code Authorization: Bearer <accessToken>}. */
public record AuthResponse(String accessToken, String tokenType, long expiresIn, Instant expiresAt,
                           CustomerResponse customer) {
}
