package com.smartlb.gateway.server.dto;

import com.smartlb.gateway.common.validation.NullOrNotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Partial update: omitted ({@code null}) fields are left unchanged. A blank {@code containerName} removes the
 * container link (the server goes back to the HTTP lifecycle hooks).
 */
public record UpdateBackendServerRequest(
        @NullOrNotBlank @Size(max = 100) String serverName,
        @NullOrNotBlank @Size(max = 2048) String baseUrl,
        @Size(max = 255) @Pattern(regexp = "^/\\S*$", message = "must start with '/' and contain no spaces")
        String healthEndpoint,
        @Size(max = 255) @Pattern(regexp = "^/\\S*$", message = "must start with '/' and contain no spaces")
        String metricsEndpoint,
        @Size(max = 128) String containerName) {
}
