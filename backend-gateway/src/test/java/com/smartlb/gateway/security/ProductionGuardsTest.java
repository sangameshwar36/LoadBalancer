package com.smartlb.gateway.security;

import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.proxy.ProxyForwarder;
import com.smartlb.gateway.proxy.ProxyProperties;
import com.smartlb.gateway.proxy.RouteTarget;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runtime SSRF re-check in the proxy and the production JWT secret guard. */
class ProductionGuardsTest {

    @Test
    void proxyRefusesToForwardToMetadataAddressEvenIfAlreadyRegistered() {
        BackendUrlPolicy policy = new BackendUrlPolicy(true, InetAddress::getAllByName);
        ProxyForwarder forwarder = new ProxyForwarder(
                new ProxyProperties(Duration.ofSeconds(1), Duration.ofSeconds(1), 1024, Set.of(502, 503, 504)),
                policy);
        RouteTarget target = new RouteTarget(UUID.randomUUID(), "imds", "http://169.254.169.254",
                ServerStatus.HEALTHY, 50);

        ProxyForwarder.Attempt a = forwarder.forward(target, new ProxyForwarder.ForwardRequest(
                "GET", "/latest/meta-data", Map.of(), new byte[0], "203.0.113.7", "site.example", "https"));

        assertThat(a.response()).isNull();
        assertThat(a.error()).isInstanceOf(ProxyForwarder.BlockedBackendException.class);
        assertThat(a.isFailure(Set.of())).isTrue(); // counted as a passive failure and retried elsewhere
    }

    @Test
    void unresolvedJwtSecretPlaceholderFailsStartupWithAClearMessage() {
        assertThatThrownBy(() -> new JwtService(new JwtProperties("${JWT_SECRET}", Duration.ofHours(1), "x")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET is not set");
    }
}
