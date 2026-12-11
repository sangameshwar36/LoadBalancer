package com.smartlb.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.monitoring.MetricCollectionCoordinator;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.support.FakeHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end reverse proxy tests: MockMvc requests carrying a {@code Host} header go through the real filter and
 * are forwarded over real HTTP to scriptable fake backends. Scores and statuses are set directly so routing is
 * deterministic in expectation; the traffic-triggered poll cycle is pushed out of reach so nothing rescores
 * the pool mid-test.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReverseProxyIntegrationTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",
                () -> "jdbc:h2:mem:proxy-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        r.add("smartlb.poller.request-threshold", () -> 1_000_000);
        r.add("smartlb.proxy.read-timeout", () -> "1s");
        r.add("smartlb.proxy.max-request-body", () -> 4096);
        // 429 listed on purpose: ProxyProperties must drop it, so a backend's 429 is still never retried.
        r.add("smartlb.proxy.retry-statuses", () -> "429,502,503,504");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired BackendServerRepository servers;
    @Autowired MetricCollectionCoordinator coordinator;
    @Autowired PlatformTransactionManager txManager;

    private final List<FakeHttpServer> backends = new ArrayList<>();

    @AfterEach
    void tearDown() {
        backends.forEach(FakeHttpServer::close);
    }

    // ------------------------------------------------------------------ routing strategies

    @Test
    void aiWeightedRoutesSampleClgProportionallyToAiScore() throws Exception {
        String token = register();
        String site = createWebsite(token, "sample-clg.local", "AI_WEIGHTED");
        Map<String, Double> scores = Map.of("Server-1", 80.0, "Server-2", 50.0, "Server-3", 20.0);
        Map<String, String> ids = new HashMap<>();
        for (var e : scores.entrySet()) {
            ids.put(e.getKey(), addServer(token, site, e.getKey(), page(e.getKey()).url()));
            setServer(ids.get(e.getKey()), e.getValue(), ServerStatus.HEALTHY);
        }

        int n = 1500;
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < n; i++) {
            MvcResult r = mvc.perform(get("/departments.html").header("Host", "sample-clg.local:8080"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(ReverseProxyFilter.HDR_WEBSITE, "sample_clg"))
                    .andReturn();
            String target = r.getResponse().getHeader(ReverseProxyFilter.HDR_TARGET);
            assertThat(r.getResponse().getContentAsString()).contains("<h1>" + target + "</h1>");
            assertThat(r.getResponse().getHeader(ReverseProxyFilter.HDR_SCORE))
                    .isEqualTo(String.valueOf(scores.get(target)));
            counts.merge(target, 1, Integer::sum);
        }

        // Expected shares 80/150, 50/150, 20/150; ±5 points is > 3.5 standard deviations at n = 1500.
        assertThat(counts.get("Server-1") / (double) n).isCloseTo(80 / 150.0, within(0.05));
        assertThat(counts.get("Server-2") / (double) n).isCloseTo(50 / 150.0, within(0.05));
        assertThat(counts.get("Server-3") / (double) n).isCloseTo(20 / 150.0, within(0.05));
        assertThat(counts.get("Server-1")).isGreaterThan(counts.get("Server-2"));
        assertThat(counts.get("Server-2")).isGreaterThan(counts.get("Server-3"));

        // Every routed request feeds the hybrid poller's traffic trigger.
        assertThat(coordinator.pendingRequestCount(UUID.fromString(site))).isEqualTo(n);

        JsonNode traffic = readTree(call(token, get("/api/websites/{id}/traffic", site))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(traffic.get("totalRequests").asLong()).isEqualTo(n);
        assertThat(traffic.get("successfulResponses").asLong()).isEqualTo(n);
        assertThat(traffic.get("failedResponses").asLong()).isZero();
        assertThat(traffic.get("retriedRequests").asLong()).isZero();
        assertThat(traffic.get("totalRoutedAttempts").asLong()).isEqualTo(n);
        assertThat(traffic.get("domainHost").asText()).isEqualTo("sample-clg.local");
        double pctSum = 0;
        for (JsonNode s : traffic.get("servers")) {
            assertThat(s.get("routedRequests").asInt()).isEqualTo(counts.get(s.get("serverName").asText()));
            pctSum += s.get("percentage").asDouble();
        }
        assertThat(pctSum).isCloseTo(100.0, within(0.05));
        assertThat(traffic.get("servers").get(0).get("serverName").asText()).isEqualTo("Server-1");
    }

    @Test
    void roundRobinCyclesEvenlyAcrossHealthyServers() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "ROUND_ROBIN");
        for (String name : List.of("Server-1", "Server-2", "Server-3")) {
            setServer(addServer(token, site, name, page(name).url()), name.equals("Server-1") ? 90 : 10,
                    ServerStatus.HEALTHY);
        }
        String down = addServer(token, site, "Server-4", page("Server-4").url());
        setServer(down, 0, ServerStatus.DOWN);

        List<String> order = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            order.add(mvc.perform(get("/").header("Host", host)).andExpect(status().isOk())
                    .andReturn().getResponse().getHeader(ReverseProxyFilter.HDR_TARGET));
        }
        for (String name : List.of("Server-1", "Server-2", "Server-3")) {
            assertThat(order.stream().filter(name::equals).count()).isEqualTo(10);
        }
        assertThat(order).doesNotContain("Server-4");
        for (int i = 3; i < order.size(); i++) {
            assertThat(order.get(i)).isEqualTo(order.get(i - 3)); // strict rotation
        }
    }

    // ------------------------------------------------------------------ transparent failover

    @Test
    void topServerReturning503IsRetriedOnNextServerAndCircuitOpensAfterThreeFailures() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        FakeHttpServer broken = start().respond("*", 503, "{\"error\":\"overloaded\"}");
        String top = addServer(token, site, "Server-1", broken.url());
        setServer(top, 95, ServerStatus.HEALTHY);
        setServer(addServer(token, site, "Server-2", page("Server-2").url()), 30, ServerStatus.HEALTHY);
        setServer(addServer(token, site, "Server-3", page("Server-3").url()), 5, ServerStatus.HEALTHY);

        int retried = 0;
        for (int i = 0; i < 200 && broken.pageHits() < 3; i++) {
            MvcResult r = mvc.perform(get("/admissions.html").header("Host", host))
                    .andExpect(status().isOk())
                    .andReturn();
            String target = r.getResponse().getHeader(ReverseProxyFilter.HDR_TARGET);
            assertThat(target).isNotEqualTo("Server-1");
            if ("true".equals(r.getResponse().getHeader(ReverseProxyFilter.HDR_RETRIED))) {
                retried++;
                assertThat(target).isEqualTo("Server-2"); // next-best by aiScore, not a random pick
            }
        }
        assertThat(broken.pageHits()).isEqualTo(3);
        assertThat(retried).isEqualTo(3);

        BackendServer s1 = servers.findById(UUID.fromString(top)).orElseThrow();
        assertThat(s1.getStatus()).isEqualTo(ServerStatus.CIRCUIT_OPEN);
        assertThat(s1.getConsecutiveFailures()).isEqualTo(3);
        assertThat(s1.getAiScore()).isZero();

        // Circuit open: Server-1 receives no more traffic.
        for (int i = 0; i < 20; i++) {
            mvc.perform(get("/").header("Host", host)).andExpect(status().isOk());
        }
        assertThat(broken.pageHits()).isEqualTo(3);

        call(token, get("/api/websites/{id}/traffic", site))
                .andExpect(jsonPath("$.retriedRequests").value(3))
                .andExpect(jsonPath("$.failedResponses").value(0))
                .andExpect(jsonPath("$.servers[0].serverName").value("Server-1"))
                .andExpect(jsonPath("$.servers[0].status").value("CIRCUIT_OPEN"))
                .andExpect(jsonPath("$.servers[0].routedRequests").value(3))
                .andExpect(jsonPath("$.servers[0].failedAttempts").value(3));
    }

    @Test
    void connectionRefusedIsRetriedTransparently() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        FakeHttpServer dead = start();
        String deadUrl = dead.url();
        dead.close(); // nothing listens on this port any more
        String deadId = addServer(token, site, "Server-1", deadUrl);
        setServer(deadId, 99, ServerStatus.HEALTHY);
        setServer(addServer(token, site, "Server-2", page("Server-2").url()), 1, ServerStatus.HEALTHY);

        boolean sawRetry = false;
        for (int i = 0; i < 50 && !sawRetry; i++) {
            MvcResult r = mvc.perform(get("/contact.html").header("Host", host))
                    .andExpect(status().isOk())
                    .andExpect(header().string(ReverseProxyFilter.HDR_TARGET, "Server-2"))
                    .andReturn();
            sawRetry = "true".equals(r.getResponse().getHeader(ReverseProxyFilter.HDR_RETRIED));
        }
        assertThat(sawRetry).isTrue();
        BackendServer s1 = servers.findById(UUID.fromString(deadId)).orElseThrow();
        assertThat(s1.getConsecutiveFailures()).isEqualTo(1);
        assertThat(s1.getStatus()).isEqualTo(ServerStatus.DEGRADED);
    }

    @Test
    void readTimeoutIsRetriedOnNextServer() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "ROUND_ROBIN");
        FakeHttpServer slow = start().respond("*", new FakeHttpServer.Response(200, "slow", 3000));
        backends.add(slow);
        setServer(addServer(token, site, "Server-1", slow.url()), 50, ServerStatus.HEALTHY);
        setServer(addServer(token, site, "Server-2", page("Server-2").url()), 50, ServerStatus.HEALTHY);

        // Round robin starts at Server-1 (name order), which times out after 1 s (test read-timeout).
        mvc.perform(get("/").header("Host", host))
                .andExpect(status().isOk())
                .andExpect(header().string(ReverseProxyFilter.HDR_TARGET, "Server-2"))
                .andExpect(header().string(ReverseProxyFilter.HDR_RETRIED, "true"));
    }

    @Test
    void everyServerDownReturnsJson502() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        for (String name : List.of("Server-1", "Server-2")) {
            FakeHttpServer dead = start();
            String url = dead.url();
            dead.close();
            setServer(addServer(token, site, name, url), 50, ServerStatus.HEALTHY);
        }
        mvc.perform(get("/").header("Host", host))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.message").value("Backend server unavailable"))
                .andExpect(header().string(ReverseProxyFilter.HDR_RETRIED, "true"));
        call(token, get("/api/websites/{id}/traffic", site))
                .andExpect(jsonPath("$.totalRequests").value(1))
                .andExpect(jsonPath("$.failedResponses").value(1))
                .andExpect(jsonPath("$.totalRoutedAttempts").value(2));
    }

    // ------------------------------------------------------------------ resolution errors

    @Test
    void unknownHostReturnsJson404() throws Exception {
        mvc.perform(get("/index.html").header("Host", "Unknown-Site.local:8080"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.message").value("No active website registered for host: unknown-site.local"))
                .andExpect(jsonPath("$.path").value("/index.html"));
    }

    @Test
    void inactiveWebsiteIsNotRouted() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        addServer(token, site, "Server-1", page("Server-1").url());
        call(token, org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/websites/{id}", site),
                "{\"isActive\":false}").andExpect(status().isOk());
        mvc.perform(get("/").header("Host", host)).andExpect(status().isNotFound());
    }

    @Test
    void noRoutableServerReturnsJson503() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        FakeHttpServer b1 = page("Server-1");
        setServer(addServer(token, site, "Server-1", b1.url()), 0, ServerStatus.CIRCUIT_OPEN);
        setServer(addServer(token, site, "Server-2", page("Server-2").url()), 0, ServerStatus.DOWN);

        mvc.perform(get("/").header("Host", host))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("No healthy backend servers available"));
        assertThat(b1.pageHits()).isZero();

        // A pool with no servers at all behaves the same.
        String empty = randomHost();
        createWebsite(token, empty, "AI_WEIGHTED");
        mvc.perform(get("/").header("Host", empty)).andExpect(status().isServiceUnavailable());
    }

    // ------------------------------------------------------------------ forwarding fidelity

    @Test
    void forwardsMethodPathQueryHeadersAndBodyAndAddsProxyHeaders() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        FakeHttpServer b = start().respond("/apply/submit", 201, "{\"ok\":true}");
        backends.add(b);
        setServer(addServer(token, site, "Server-1", b.url()), 72.456, ServerStatus.HEALTHY);

        // URI form: a String template would make MockMvc re-encode the already-encoded %20.
        mvc.perform(post(java.net.URI.create("/apply/submit?course=cse&name=a%20b")).header("Host", host + ":8080")
                        .header("X-Custom", "hello")
                        .header("X-Forwarded-For", "10.0.0.1")
                        .header("Authorization", "Bearer for-the-backend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"student\":\"Asha\"}"))
                .andExpect(status().isCreated())
                .andExpect(content().json("{\"ok\":true}"))
                .andExpect(header().string("X-Backend-Header", "kept"))
                .andExpect(header().string(ReverseProxyFilter.HDR_WEBSITE, "sample_clg"))
                .andExpect(header().string(ReverseProxyFilter.HDR_TARGET, "Server-1"))
                .andExpect(header().string(ReverseProxyFilter.HDR_SCORE, "72.46"));

        FakeHttpServer.Captured req = b.lastRequest("/apply/submit");
        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.query()).isEqualTo("course=cse&name=a%20b");
        assertThat(req.body()).isEqualTo("{\"student\":\"Asha\"}");
        assertThat(req.header("X-Custom")).isEqualTo("hello");
        assertThat(req.header("Authorization")).isEqualTo("Bearer for-the-backend"); // passed through untouched
        assertThat(req.header("Content-Type")).startsWith("application/json");
        assertThat(req.header("X-Forwarded-For")).isEqualTo("10.0.0.1, 127.0.0.1");
        assertThat(req.header("X-Forwarded-Host")).isEqualTo(host + ":8080");
        assertThat(req.header("X-Forwarded-Proto")).isEqualTo("http");

        // Other methods, including HEAD.
        b.respond("/item", 204, "");
        for (String method : List.of("PUT", "PATCH", "DELETE")) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(
                            org.springframework.http.HttpMethod.valueOf(method), "/item").header("Host", host))
                    .andExpect(status().isNoContent());
            assertThat(b.lastRequest("/item").method()).isEqualTo(method);
        }
        b.respond("/page", 200, "<p>hi</p>");
        mvc.perform(head("/page").header("Host", host)).andExpect(status().isOk());
        assertThat(b.lastRequest("/page").method()).isEqualTo("HEAD");
    }

    @Test
    void stripsHopByHopHeadersBothWaysAndRelaysChunkedResponses() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        FakeHttpServer b = start().respondRaw("/stream", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Content-Type", "text/plain");
            ex.getResponseHeaders().add("Keep-Alive", "timeout=5");
            ex.getResponseHeaders().add("Proxy-Authenticate", "Basic");
            ex.getResponseHeaders().add("Connection", "X-Backend-Internal");
            ex.getResponseHeaders().add("X-Backend-Internal", "secret");
            ex.getResponseHeaders().add("X-Backend-Header", "kept");
            ex.sendResponseHeaders(200, 0); // length 0 = Transfer-Encoding: chunked
            try (var os = ex.getResponseBody()) {
                for (int i = 0; i < 50; i++) {
                    os.write(("chunk-" + i + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    os.flush();
                }
            }
        });
        setServer(addServer(token, site, "Server-1", b.url()), 70, ServerStatus.HEALTHY);

        MvcResult r = mvc.perform(post("/stream").header("Host", host)
                        .header("Connection", "keep-alive, X-Client-Hop")
                        .header("Keep-Alive", "timeout=30")
                        .header("Proxy-Authorization", "Basic c2VjcmV0")
                        .header("X-Client-Hop", "drop-me")
                        .header("X-Custom", "kept")
                        .content("payload"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Backend-Header", "kept"))
                .andExpect(header().doesNotExist("Transfer-Encoding"))
                .andExpect(header().doesNotExist("Keep-Alive"))
                .andExpect(header().doesNotExist("Connection"))
                .andExpect(header().doesNotExist("Proxy-Authenticate"))
                .andExpect(header().doesNotExist("X-Backend-Internal"))
                .andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(body).startsWith("chunk-0\n").endsWith("chunk-49\n");
        assertThat(body.lines()).hasSize(50);

        FakeHttpServer.Captured req = b.lastRequest("/stream");
        assertThat(req.body()).isEqualTo("payload");
        assertThat(req.header("X-Custom")).isEqualTo("kept");
        assertThat(req.header("Proxy-Authorization")).isNull();
        assertThat(req.header("Keep-Alive")).isNull();
        assertThat(req.header("X-Client-Hop")).isNull();
        assertThat(req.header("Transfer-Encoding")).isNull();
    }

    @Test
    void requestBodyOverTheLimitIs413AndNeverForwarded() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        FakeHttpServer b = page("Server-1");
        setServer(addServer(token, site, "Server-1", b.url()), 70, ServerStatus.HEALTHY);

        mvc.perform(post("/upload").header("Host", host).content(new byte[4097]))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.message").value("Request body exceeds 4096 bytes"));
        mvc.perform(post("/upload").header("Host", host).content(new byte[4096])).andExpect(status().isOk());
        assertThat(b.hits("/upload")).isEqualTo(1);
    }

    @Test
    void managementPathsAreNeverProxied() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        FakeHttpServer b = page("Server-1");
        addServer(token, site, "Server-1", b.url());

        mvc.perform(get("/api/does-not-exist").header("Host", host)).andExpect(status().isUnauthorized());
        call(token, get("/api/does-not-exist").header("Host", host))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("No endpoint GET /api/does-not-exist"));
        mvc.perform(get("/actuator/health").header("Host", host)).andExpect(status().isOk());
        mvc.perform(get("/api/websites").header("Host", host)).andExpect(status().isUnauthorized());
        // Wrong method on an API path is still 405, not swallowed by the proxy.
        call(token, post("/api/websites/{id}/traffic", site)).andExpect(status().isMethodNotAllowed());
        assertThat(b.pageHits()).isZero();
    }

    @Test
    void trafficEndpointIsTenantScoped() throws Exception {
        String owner = register();
        String other = register();
        String site = createWebsite(owner, randomHost(), "AI_WEIGHTED");
        call(owner, get("/api/websites/{id}/traffic", site))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRequests").value(0))
                .andExpect(jsonPath("$.servers.length()").value(0));
        call(other, get("/api/websites/{id}/traffic", site)).andExpect(status().isNotFound());
        mvc.perform(get("/api/websites/{id}/traffic", site)).andExpect(status().isUnauthorized());
    }

    // ------------------------------------------------------------------ rate limiting

    @Test
    void perClientLimitAnswers429WithRateLimitHeadersAndIgnoresSpoofedForwardedFor() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        FakeHttpServer backend = page("Server-1");
        addServer(token, site, "Server-1", backend.url());
        call(token, put("/api/websites/{id}", site), "{\"perClientRequestsPerSecond\":1,\"perClientBurstCapacity\":3}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.perClientRequestsPerSecond").value(1))
                .andExpect(jsonPath("$.perClientBurstCapacity").value(3));

        for (int remaining = 2; remaining >= 0; remaining--) {
            mvc.perform(get("/").header("Host", host).with(from("203.0.113.7")))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-RateLimit-Limit", "3"))
                    .andExpect(header().string("X-RateLimit-Remaining", String.valueOf(remaining)))
                    .andExpect(header().exists("X-RateLimit-Reset"))
                    .andExpect(header().string(ReverseProxyFilter.HDR_RL_SCOPE, "client"));
        }
        MvcResult limited = mvc.perform(get("/").header("Host", host).with(from("203.0.113.7")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("X-RateLimit-Limit", "3"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(jsonPath("$.status").value(429))
                .andReturn();
        long retryAfter = Long.parseLong(limited.getResponse().getHeader("Retry-After"));
        assertThat(retryAfter).isBetween(1L, 2L);
        assertThat(Long.parseLong(limited.getResponse().getHeader("X-RateLimit-Reset"))).isBetween(1L, 4L);

        // A forged X-Forwarded-For does not buy a fresh bucket: no trusted proxies, so the TCP peer is the client.
        mvc.perform(get("/").header("Host", host).header("X-Forwarded-For", "198.51.100.1")
                        .with(from("203.0.113.7")))
                .andExpect(status().isTooManyRequests());
        // Another client has its own bucket.
        mvc.perform(get("/").header("Host", host).with(from("203.0.113.8"))).andExpect(status().isOk());

        assertThat(backend.pageHits()).isEqualTo(4); // refused requests never reached the backend
        call(token, get("/api/websites/{id}/traffic", site))
                .andExpect(jsonPath("$.totalRequests").value(6))
                .andExpect(jsonPath("$.acceptedRequests").value(4))
                .andExpect(jsonPath("$.rejectedRateLimited").value(2))
                .andExpect(jsonPath("$.successfulResponses").value(4))
                .andExpect(jsonPath("$.failedResponses").value(0))
                .andExpect(jsonPath("$.retriedRequests").value(0));
        assertThat(coordinator.pendingRequestCount(UUID.fromString(site))).isEqualTo(4);
    }

    @Test
    void websiteWideLimitIsSharedByAllClientsAndCanBeRemoved() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "AI_WEIGHTED");
        addServer(token, site, "Server-1", page("Server-1").url());
        call(token, put("/api/websites/{id}", site), "{\"requestsPerSecond\":1,\"burstCapacity\":2}")
                .andExpect(status().isOk());

        mvc.perform(get("/").header("Host", host).with(from("203.0.113.1"))).andExpect(status().isOk());
        mvc.perform(get("/").header("Host", host).with(from("203.0.113.2"))).andExpect(status().isOk())
                .andExpect(header().string(ReverseProxyFilter.HDR_RL_SCOPE, "website"));
        mvc.perform(get("/").header("Host", host).with(from("203.0.113.3")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(ReverseProxyFilter.HDR_RL_SCOPE, "website"))
                .andExpect(header().exists("Retry-After"));

        call(token, put("/api/websites/{id}", site), "{\"requestsPerSecond\":0}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestsPerSecond").doesNotExist());
        mvc.perform(get("/").header("Host", host).with(from("203.0.113.3")))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("X-RateLimit-Limit"));
    }

    @Test
    void rateLimitSettingsAreValidated() throws Exception {
        String token = register();
        String site = createWebsite(token, randomHost(), "AI_WEIGHTED");
        call(token, put("/api/websites/{id}", site), "{\"requestsPerSecond\":10,\"burstCapacity\":5}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.burstCapacity").exists());
        call(token, put("/api/websites/{id}", site), "{\"perClientRequestsPerSecond\":-1}")
                .andExpect(status().isBadRequest());
        call(token, put("/api/websites/{id}", site), "{\"requestsPerSecond\":10}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestsPerSecond").value(10));
        call(token, put("/api/websites/{id}", site), "{\"burstCapacity\":9}") // below the stored rate
                .andExpect(status().isBadRequest());
    }

    @Test
    void backend429IsPassedThroughAndNeverRetried() throws Exception {
        String token = register();
        String host = randomHost();
        String site = createWebsite(token, host, "ROUND_ROBIN");
        FakeHttpServer a = start().respond("*", 429, "{\"error\":\"slow down\"}");
        FakeHttpServer b = start().respond("*", 429, "{\"error\":\"slow down\"}");
        String idA = addServer(token, site, "Server-1", a.url());
        addServer(token, site, "Server-2", b.url());

        mvc.perform(get("/x").header("Host", host))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().doesNotExist(ReverseProxyFilter.HDR_RETRIED));

        assertThat(a.pageHits() + b.pageHits()).isEqualTo(1); // one attempt only
        assertThat(servers.findById(UUID.fromString(idA)).orElseThrow().getConsecutiveFailures()).isZero();
        call(token, get("/api/websites/{id}/traffic", site))
                .andExpect(jsonPath("$.retriedRequests").value(0))
                .andExpect(jsonPath("$.rejectedRateLimited").value(0)) // the gateway did not refuse it
                .andExpect(jsonPath("$.servers[0].failedAttempts").value(0))
                .andExpect(jsonPath("$.servers[1].failedAttempts").value(0));
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor from(String ip) {
        return r -> {
            r.setRemoteAddr(ip);
            return r;
        };
    }

    // ------------------------------------------------------------------ helpers

    private FakeHttpServer start() {
        FakeHttpServer s = FakeHttpServer.start();
        backends.add(s);
        return s;
    }

    /** A backend that serves every page path with its own name, so tests can see who answered. */
    private FakeHttpServer page(String name) {
        return start().respond("*", new FakeHttpServer.Response(200, "<h1>" + name + "</h1>", 0));
    }

    private void setServer(String id, double score, ServerStatus status) {
        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            BackendServer b = servers.findById(UUID.fromString(id)).orElseThrow();
            b.setAiScore(score);
            b.setStatus(status);
        });
    }

    private static String randomHost() {
        return "proxy-" + UUID.randomUUID().toString().substring(0, 8) + ".local";
    }

    private String register() throws Exception {
        String email = "proxy-" + UUID.randomUUID() + "@example.com";
        return readTree(mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"T\",\"email\":\"" + email + "\",\"password\":\"password123\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
                .get("accessToken").asText();
    }

    private String createWebsite(String token, String host, String strategy) throws Exception {
        return readTree(call(token, post("/api/websites"), "{\"name\":\"sample_clg\",\"domainHost\":\"" + host
                + "\",\"routingStrategy\":\"" + strategy + "\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();
    }

    private String addServer(String token, String site, String name, String url) throws Exception {
        return readTree(call(token, post("/api/websites/{id}/servers", site),
                "{\"serverName\":\"" + name + "\",\"baseUrl\":\"" + url + "\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();
    }

    private ResultActions call(String token, MockHttpServletRequestBuilder req) throws Exception {
        return call(token, req, null);
    }

    private ResultActions call(String token, MockHttpServletRequestBuilder req, String body) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) {
            req.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(req);
    }

    private JsonNode readTree(String s) {
        try {
            return json.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
