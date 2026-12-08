package com.smartlb.gateway.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Outbound-request (SSRF) policy for customer-registered backend URLs ({@code smartlb.security.*}).
 *
 * @param allowPrivateBackends whether {@code baseUrl}s may point at loopback, link-local or RFC-1918 private
 *                             addresses. {@code true} for local dev and tests (so {@code http://127.0.0.1:9001}
 *                             works), {@code false} in production. Cloud metadata addresses are blocked either way.
 */
@ConfigurationProperties(prefix = "smartlb.security")
public record BackendSecurityProperties(@DefaultValue("true") boolean allowPrivateBackends) {
}
