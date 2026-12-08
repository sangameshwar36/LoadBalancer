package com.smartlb.gateway.security;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * @param secret     HMAC-SHA256 signing key, Base64 encoded, at least 256 bits once decoded.
 * @param expiration token lifetime.
 * @param issuer     value of the {@code iss} claim, checked on every request.
 */
@Validated
@ConfigurationProperties(prefix = "smartlb.security.jwt")
public record JwtProperties(@NotBlank String secret, @NotNull Duration expiration, @NotBlank String issuer) {
}
