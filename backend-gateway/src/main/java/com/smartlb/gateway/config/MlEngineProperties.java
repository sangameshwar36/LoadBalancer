package com.smartlb.gateway.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/** Connection settings for the Python ml-engine (consumed by the scorer client in Prompt 3). */
@Validated
@ConfigurationProperties(prefix = "smartlb.ml-engine")
public record MlEngineProperties(@NotBlank String baseUrl, @NotNull Duration timeout) {
}
