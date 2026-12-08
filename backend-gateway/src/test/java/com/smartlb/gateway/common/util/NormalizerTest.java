package com.smartlb.gateway.common.util;

import com.smartlb.gateway.common.exception.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NormalizerTest {

    @ParameterizedTest
    @CsvSource({
            "sample-clg.local, sample-clg.local",
            "Sample-CLG.Local, sample-clg.local",
            "  sample-clg.local  , sample-clg.local",
            "sample-clg.local:8080, sample-clg.local",
            "http://sample-clg.local, sample-clg.local",
            "HTTPS://Sample-CLG.local:443/home?x=1#top, sample-clg.local",
            "sample-clg.local., sample-clg.local",
            "user@sample-clg.local, sample-clg.local",
            "localhost, localhost"
    })
    void normalizesHosts(String raw, String expected) {
        assertThat(HostNormalizer.normalize(raw, "domainHost")).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bad host", "-leading.local", "trailing-.local", "under_score.local", "a..b",
            "http://", ":8080", "exa!mple.com"})
    void rejectsInvalidHosts(String raw) {
        assertThatThrownBy(() -> HostNormalizer.normalize(raw, "domainHost"))
                .isInstanceOf(BadRequestException.class);
    }

    @ParameterizedTest
    @CsvSource({
            "http://127.0.0.1:9001, http://127.0.0.1:9001",
            "http://127.0.0.1:9001/, http://127.0.0.1:9001",
            "HTTP://LOCALHOST:9001//, http://localhost:9001",
            "http://127.0.0.1:80, http://127.0.0.1",
            "https://api.example.com:443/, https://api.example.com",
            "https://api.example.com:8443/v1/, https://api.example.com:8443/v1",
            "http://[::1]:9001, http://[::1]:9001"
    })
    void normalizesBaseUrls(String raw, String expected) {
        assertThat(UrlNormalizer.normalizeBaseUrl(raw, "baseUrl")).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://127.0.0.1", "127.0.0.1:9001", "//127.0.0.1", "http://", "not a url",
            "http://u:p@127.0.0.1", "http://127.0.0.1/?q=1", "http://127.0.0.1/#f", "http://127.0.0.1:0",
            "http://127.0.0.1:70000", "javascript:alert(1)"})
    void rejectsInvalidBaseUrls(String raw) {
        assertThatThrownBy(() -> UrlNormalizer.normalizeBaseUrl(raw, "baseUrl"))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void endpointPathsDefaultAndGetLeadingSlash() {
        assertThat(UrlNormalizer.normalizePath(null, "/health")).isEqualTo("/health");
        assertThat(UrlNormalizer.normalizePath("  ", "/health")).isEqualTo("/health");
        assertThat(UrlNormalizer.normalizePath("status", "/health")).isEqualTo("/status");
        assertThat(UrlNormalizer.normalizePath("/metrics", "/metrics")).isEqualTo("/metrics");
    }
}
