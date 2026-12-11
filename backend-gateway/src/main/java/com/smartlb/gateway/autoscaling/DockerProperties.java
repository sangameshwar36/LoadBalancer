package com.smartlb.gateway.autoscaling;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Docker container lifecycle for backends registered with a {@code containerName} ({@code smartlb.docker.*}).
 *
 * @param enabled              master switch; when false, servers with a {@code containerName} fall back to the HTTP
 *                             {@code /lifecycle/pause|resume} hooks and registering a container name is refused
 * @param host                 Docker daemon endpoint, e.g. {@code unix:///var/run/docker.sock}
 * @param containerNamePrefix  required prefix of every {@code containerName}, so a tenant can only ever control the
 *                             backend containers meant for it, never the gateway, database or other host containers.
 *                             Empty disables the check (single-tenant setups only)
 * @param stopTimeout          grace period {@code docker stop} gives the process before SIGKILL
 * @param startTimeout         how long a woken container may take until its health endpoint answers 2xx
 * @param healthPollInterval   gap between two health checks while waiting for a started container
 * @param apiTimeout           connect/response timeout of Docker API calls
 */
@Validated
@ConfigurationProperties(prefix = "smartlb.docker")
public record DockerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("unix:///var/run/docker.sock") @NotBlank String host,
        @DefaultValue("smartlb-server-") @NotNull String containerNamePrefix,
        @DefaultValue("10s") @NotNull Duration stopTimeout,
        @DefaultValue("30s") @NotNull Duration startTimeout,
        @DefaultValue("500ms") @NotNull Duration healthPollInterval,
        @DefaultValue("30s") @NotNull Duration apiTimeout) {
}
