package com.smartlb.gateway.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClientIpResolverTest {

    private final ClientIpResolver none = new ClientIpResolver(List.of());
    private final ClientIpResolver proxies = new ClientIpResolver(List.of("10.0.0.0/8", "192.168.1.5", "fd00::/8"));

    @Test
    void withoutTrustedProxiesForwardedForIsIgnored() {
        assertThat(none.clientKey("203.0.113.7", List.of("198.51.100.1"))).isEqualTo("203.0.113.7");
        assertThat(none.clientKey("10.0.0.2", List.of("198.51.100.1"))).isEqualTo("10.0.0.2");
    }

    @Test
    void untrustedPeerIsTheClientEvenWithForwardedFor() {
        assertThat(proxies.clientKey("203.0.113.7", List.of("198.51.100.1, 10.0.0.3"))).isEqualTo("203.0.113.7");
    }

    @Test
    void trustedPeerWalksForwardedForFromTheRight() {
        // client-forged leftmost entry is never reached: 198.51.100.9 is the first untrusted hop from the right
        assertThat(proxies.clientKey("10.0.0.2", List.of("1.1.1.1, 198.51.100.9, 192.168.1.5")))
                .isEqualTo("198.51.100.9");
        assertThat(proxies.clientKey("10.0.0.2", List.of("1.1.1.1", "198.51.100.9:4711")))
                .isEqualTo("198.51.100.9");
        // all hops are our proxies: leftmost known
        assertThat(proxies.clientKey("10.0.0.2", List.of("10.1.1.1, 10.2.2.2"))).isEqualTo("10.1.1.1");
        // no header: the proxy itself
        assertThat(proxies.clientKey("10.0.0.2", List.of())).isEqualTo("10.0.0.2");
    }

    @Test
    void malformedOrHostNameHopsStopTheWalk() {
        assertThat(proxies.clientKey("10.0.0.2", List.of("198.51.100.9, evil.example.com"))).isEqualTo("10.0.0.2");
        assertThat(proxies.clientKey("10.0.0.2", List.of("198.51.100.9, 999.1.1.1"))).isEqualTo("10.0.0.2");
        assertThat(proxies.clientKey("10.0.0.2", List.of("garbage, 10.0.0.9"))).isEqualTo("10.0.0.9");
        assertThat(ClientIpResolver.parseLiteral("localhost")).isNull(); // never resolved via DNS
    }

    @Test
    void ipv6ClientsAreKeyedByTheirSlash64() {
        String a = none.clientKey("2001:db8:1:2:aaaa::1", List.of());
        String b = none.clientKey("2001:db8:1:2:bbbb::99", List.of());
        assertThat(a).isEqualTo("2001:0db8:0001:0002::/64").isEqualTo(b);
        assertThat(none.clientKey("2001:db8:1:3::1", List.of())).isNotEqualTo(a);
        assertThat(proxies.clientKey("fd00::1", List.of("[2001:db8:9::5]:443"))).isEqualTo("2001:0db8:0009:0000::/64");
        assertThat(none.clientKey("::ffff:203.0.113.7", List.of())).isEqualTo("203.0.113.7");
    }

    @Test
    void badTrustedProxyConfigFailsFast() {
        assertThatThrownBy(() -> new ClientIpResolver(List.of("proxy.internal"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClientIpResolver(List.of("10.0.0.0/33"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(new ClientIpResolver(List.of("", " ")).clientKey("10.0.0.1", List.of("1.2.3.4"))).isEqualTo("10.0.0.1");
    }
}
