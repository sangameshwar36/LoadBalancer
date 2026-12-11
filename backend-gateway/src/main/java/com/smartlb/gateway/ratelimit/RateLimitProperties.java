package com.smartlb.gateway.ratelimit;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.List;

/**
 * Gateway-wide settings of the proxy rate limiter ({@code smartlb.rate-limit.*}). The limits themselves are per
 * website ({@code Website.requestsPerSecond} etc.).
 *
 * @param trustedProxies     IPs / CIDRs of reverse proxies in front of the gateway whose {@code X-Forwarded-For} may
 *                           be believed. Empty (default): the client is the TCP peer and {@code X-Forwarded-For} is
 *                           ignored, so it can never be spoofed. Not needed when {@code server.forward-headers-strategy
 *                           =native} already resolves the client (the production Caddy setup)
 * @param maxTrackedClients  most per-client buckets kept in memory (least recently used are dropped first)
 * @param clientIdleTimeout  a client's bucket is dropped after this long without requests (it would be full again)
 */
@Validated
@ConfigurationProperties(prefix = "smartlb.rate-limit")
public record RateLimitProperties(
        @DefaultValue List<String> trustedProxies,
        @DefaultValue("100000") @Min(100) int maxTrackedClients,
        @DefaultValue("10m") @NotNull Duration clientIdleTimeout) {
}
