package com.smartlb.gateway.server.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * {@code healthEndpoint} / {@code metricsEndpoint} are optional and default to {@code /health} and {@code /metrics}.
 */
public record CreateBackendServerRequest(
        @NotBlank @Size(max = 100) String serverName,
        @NotBlank @Size(max = 2048) String baseUrl,
        @Size(max = 255) @Pattern(regexp = "^/\\S*$", message = "must start with '/' and contain no spaces")
        String healthEndpoint,
        @Size(max = 255) @Pattern(regexp = "^/\\S*$", message = "must start with '/' and contain no spaces")
        String metricsEndpoint) {
}
