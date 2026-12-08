package com.smartlb.gateway.proxy;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ProxyForwarderHeadersTest {

    private static Map<String, List<String>> headers() {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Connection", List.of("keep-alive, X-Hop"));
        h.put("Keep-Alive", List.of("timeout=5"));
        h.put("Transfer-Encoding", List.of("chunked"));
        h.put("Content-Length", List.of("12"));
        h.put("Proxy-Authorization", List.of("Basic Zm9vOmJhcg=="));
        h.put("Proxy-Authenticate", List.of("Basic"));
        h.put("Upgrade", List.of("websocket"));
        h.put("X-Hop", List.of("1"));
        h.put("Accept", List.of("text/html"));
        h.put("Set-Cookie", List.of("a=1", "b=2"));
        return h;
    }

    @Test
    void requestSideDropsHopByHopConnectionTokensAndForwardedHeaders() {
        Map<String, List<String>> h = headers();
        h.put("X-Forwarded-For", List.of("1.2.3.4"));
        assertThat(ProxyForwarder.forwardableRequestHeaders(h)).containsOnlyKeys("Accept", "Set-Cookie");
    }

    @Test
    void responseSideDropsHopByHopFramingAndSmartLbHeaders() {
        Map<String, List<String>> h = headers();
        h.put("X-SmartLB-Target-Server", List.of("spoofed"));
        h.put(":status", List.of("200"));
        assertThat(ProxyForwarder.forwardableResponseHeaders(h))
                .containsOnlyKeys("Accept", "Set-Cookie")
                .containsEntry("Set-Cookie", List.of("a=1", "b=2"));
    }
}
