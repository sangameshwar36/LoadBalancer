package com.smartlb.gateway.proxy;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.Set;

/**
 * Settings of the Host-header reverse proxy ({@code smartlb.proxy.*}).
 *
 * @param connectTimeout  TCP connect timeout to a backend; exceeding it counts as a connection failure
 * @param readTimeout     time allowed until the backend sends its response headers
 * @param maxRequestBody  largest request body (bytes) the proxy buffers for forwarding and retry; larger is 413
 * @param retryStatuses   backend statuses treated as a passive failure and retried once on another server
 */
@Validated
@ConfigurationProperties(prefix = "smartlb.proxy")
public record ProxyProperties(
        @NotNull Duration connectTimeout,
        @NotNull Duration readTimeout,
        @Min(0) long maxRequestBody,
        @NotNull Set<Integer> retryStatuses) {
}
