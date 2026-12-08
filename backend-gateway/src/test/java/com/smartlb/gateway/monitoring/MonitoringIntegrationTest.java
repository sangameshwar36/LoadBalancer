package com.smartlb.gateway.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.smartlb.gateway.domain.ServerMetricLog;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.ServerMetricLogRepository;
import com.smartlb.gateway.support.FakeHttpServer;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end poll cycles against real HTTP: fake backends ({@code /health}, {@code /metrics}) and a fake
 * ml-engine ({@code POST /score}) that scores {@code 100 - cpu_usage}, so results are easy to assert.
 * Scheduling is off (test profile); cycles are driven through the API and the coordinator.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MonitoringIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final FakeHttpServer ML = FakeHttpServer.start();

    static {
        healthyMl();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("smartlb.ml-engine.base-url", ML::url);
        r.add("spring.datasource.url",
                () -> "jdbc:h2:mem:monitoring-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired MetricCollectionCoordinator coordinator;
    @Autowired MetricRetentionJob retentionJob;
    @Autowired MetricSmoother smoother;
    @Autowired BackendServerRepository servers;
    @Autowired ServerMetricLogRepository metricLogs;

    private final List<FakeHttpServer> backends = new ArrayList<>();

    @AfterEach
    void tearDown() {
        backends.forEach(FakeHttpServer::close);
        healthyMl();
    }

    @AfterAll
    static void stopMl() {
        ML.close();
    }

    // ------------------------------------------------------------------ happy path

    @Test
    void pollNowCollectsMetricsAndAppliesMlScores() throws Exception {
        String token = register();
        String site = createWebsite(token);
        String s1 = addServer(token, site, "Server-1", backend(20, 30, 50, 5, 0.0));
        addServer(token, site, "Server-2", backend(50, 40, 100, 10, 0.0));
        addServer(token, site, "Server-3", backend(80, 50, 300, 20, 0.0));

        call(token, get("/api/websites/{id}/metrics/latest", site))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.servers[0].aiScore").value(50.0))
                .andExpect(jsonPath("$.servers[0].lastCheckedAt").value(nullValue()))
                .andExpect(jsonPath("$.servers[0].metricsSource").value(nullValue()));

        int mlCallsBefore = ML.hits("/score");
        call(token, post("/api/websites/{id}/poll-now", site))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cycle.trigger").value("MANUAL"))
                .andExpect(jsonPath("$.cycle.scoringSource").value("ML_ENGINE"))
                .andExpect(jsonPath("$.cycle.modelVersion").value("fake-ml-1"))
                .andExpect(jsonPath("$.cycle.serversPolled").value(3))
                .andExpect(jsonPath("$.cycle.healthy").value(3))
                .andExpect(jsonPath("$.latest.servers.length()").value(3));
        assertThat(ML.hits("/score")).isEqualTo(mlCallsBefore + 1);

        call(token, get("/api/websites/{id}/metrics/latest", site))
                .andExpect(jsonPath("$.domainHost").exists())
                .andExpect(jsonPath("$.servers[0].serverName").value("Server-1"))
                .andExpect(jsonPath("$.servers[0].aiScore").value(80.0))
                .andExpect(jsonPath("$.servers[1].aiScore").value(50.0))
                .andExpect(jsonPath("$.servers[2].aiScore").value(20.0))
                .andExpect(jsonPath("$.servers[0].status").value("HEALTHY"))
                .andExpect(jsonPath("$.servers[0].consecutiveFailures").value(0))
                .andExpect(jsonPath("$.servers[0].lastCheckedAt").value(notNullValue()))
                .andExpect(jsonPath("$.servers[0].metricsSource").value("SMOOTHED"))
                .andExpect(jsonPath("$.servers[0].metrics.cpuUsage").value(20.0))
                .andExpect(jsonPath("$.servers[0].metrics.memoryUsage").value(30.0))
                .andExpect(jsonPath("$.servers[0].metrics.responseTimeMs").value(50.0))
                .andExpect(jsonPath("$.servers[0].metrics.activeConnections").value(5))
                .andExpect(jsonPath("$.servers[0].metrics.errorRate").value(0.0));

        // The request ml-engine received follows CONTRACTS.md §2.
        JsonNode req = MAPPER.readTree(last(ML.requestBodies("/score")));
        assertThat(req.get("website_id").asText()).isEqualTo(site);
        assertThat(req.get("routing_strategy").asText()).isEqualTo("AI_WEIGHTED");
        JsonNode first = req.get("servers").get(0);
        assertThat(first.get("server_id").asText()).isEqualTo(s1);
        assertThat(first.get("status").asText()).isEqualTo("HEALTHY");
        assertThat(first.get("metrics").get("cpu_usage").asDouble()).isEqualTo(20.0);
        assertThat(first.get("metrics").get("active_requests").asInt()).isEqualTo(5);
        assertThat(first.get("history").size()).isEqualTo(1);

        assertThat(metricLogs.countByBackendServerId(UUID.fromString(s1))).isEqualTo(1);
    }

    @Test
    void emaSmoothsSuccessiveSamplesAndHistoryKeepsRawValues() throws Exception {
        String token = register();
        String site = createWebsite(token);
        FakeHttpServer b = FakeHttpServer.backend(20, 30, 100, 1, 0.0);
        backends.add(b);
        String id = addServer(token, site, "Server-1", b.url());

        pollNow(token, site);
        b.metrics(80, 30, 2000, 1, 0.0);
        pollNow(token, site);

        // smoothed = 0.7 * new + 0.3 * previous
        call(token, get("/api/websites/{id}/metrics/latest", site))
                .andExpect(jsonPath("$.servers[0].metrics.cpuUsage").value(62.0))
                .andExpect(jsonPath("$.servers[0].metrics.responseTimeMs").value(1430.0))
                .andExpect(jsonPath("$.servers[0].aiScore").value(closeTo(38.0, 1e-9)));
        assertThat(MAPPER.readTree(last(ML.requestBodies("/score")))
                .at("/servers/0/metrics/cpu_usage").asDouble()).isEqualTo(62.0, org.assertj.core.data.Offset.offset(1e-9));

        // History stores the raw samples, oldest first, each stamped with the score its cycle assigned.
        call(token, get("/api/websites/{id}/metrics/history?limit=50", site))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.limit").value(50))
                .andExpect(jsonPath("$.servers[0].serverId").value(id))
                .andExpect(jsonPath("$.servers[0].samples.length()").value(2))
                .andExpect(jsonPath("$.servers[0].samples[0].cpuUsage").value(20.0))
                .andExpect(jsonPath("$.servers[0].samples[1].cpuUsage").value(80.0))
                .andExpect(jsonPath("$.servers[0].samples[0].aiScore").value(80.0))
                .andExpect(jsonPath("$.servers[0].samples[1].aiScore").value(38.0));

        // After a restart (no in-memory state) the first sample is blended with the last stored log.
        smoother.forget(UUID.fromString(id));
        b.metrics(50, 30, 100, 1, 0.0);
        pollNow(token, site);
        call(token, get("/api/websites/{id}/metrics/latest", site))
                .andExpect(jsonPath("$.servers[0].metrics.cpuUsage").value(59.0)); // 0.7*50 + 0.3*80
    }

    // ------------------------------------------------------------------ circuit breaker

    @Test
    void circuitOpensAfterThreeHealthFailuresAndRecoveryProbeClosesIt() throws Exception {
        String token = register();
        String site = createWebsite(token);
        addServer(token, site, "Server-1", backend(20, 30, 50, 1, 0.0));
        FakeHttpServer flaky = FakeHttpServer.backend(30, 30, 50, 1, 0.0);
        backends.add(flaky);
        addServer(token, site, "Server-2", flaky.url());

        pollNow(token, site);
        assertServer(token, site, 1, "HEALTHY", 0);
        int metricsHits = flaky.hits("/metrics");

        flaky.respond("/health", 503, "{\"status\":\"DOWN\"}");
        pollNow(token, site);
        assertServer(token, site, 1, "DEGRADED", 1);
        pollNow(token, site);
        assertServer(token, site, 1, "DEGRADED", 2);
        pollNow(token, site)
                .andExpect(jsonPath("$.cycle.unavailable").value(1))
                .andExpect(jsonPath("$.cycle.healthy").value(1));
        assertServer(token, site, 1, "CIRCUIT_OPEN", 3)
                .andExpect(jsonPath("$.servers[1].aiScore").value(0.0));

        // /metrics is never called while /health fails; ml-engine is told the server is CIRCUIT_OPEN.
        assertThat(flaky.hits("/metrics")).isEqualTo(metricsHits);
        JsonNode sent = MAPPER.readTree(last(ML.requestBodies("/score"))).get("servers").get(1);
        assertThat(sent.get("status").asText()).isEqualTo("CIRCUIT_OPEN");
        assertThat(sent.has("metrics")).isFalse();

        // Still probed while open (recovery probe), still failing.
        int healthHits = flaky.hits("/health");
        pollNow(token, site);
        assertThat(flaky.hits("/health")).isEqualTo(healthHits + 1);
        assertServer(token, site, 1, "CIRCUIT_OPEN", 4);

        // Recovery: 200 on /health closes the circuit and scoring resumes.
        flaky.respond("/health", 200, "{\"status\":\"UP\"}");
        pollNow(token, site);
        assertServer(token, site, 1, "HEALTHY", 0)
                .andExpect(jsonPath("$.servers[1].aiScore").value(70.0));
        assertThat(flaky.hits("/metrics")).isEqualTo(metricsHits + 1);
    }

    @Test
    void healthTimeoutCountsAsFailure() throws Exception {
        String token = register();
        String site = createWebsite(token);
        FakeHttpServer slow = FakeHttpServer.backend(20, 30, 50, 1, 0.0);
        backends.add(slow);
        slow.respond("/health", new FakeHttpServer.Response(200, "{}", 2500)); // > 1500 ms timeout
        addServer(token, site, "Server-1", slow.url());

        long t0 = System.nanoTime();
        pollNow(token, site);
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertServer(token, site, 0, "DEGRADED", 1)
                .andExpect(jsonPath("$.servers[0].lastCheckedAt").value(notNullValue()));
        assertThat(ms).isBetween(1400L, 2400L);
        assertThat(slow.hits("/metrics")).isZero();
    }

    @Test
    void brokenMetricsKeepServerUpButStoreNothing() throws Exception {
        String token = register();
        String site = createWebsite(token);
        FakeHttpServer b = FakeHttpServer.backend(20, 30, 50, 1, 0.0);
        backends.add(b);
        b.respond("/metrics", 200, "not json");
        String id = addServer(token, site, "Server-1", b.url());

        pollNow(token, site);
        assertServer(token, site, 0, "HEALTHY", 0);
        assertThat(metricLogs.countByBackendServerId(UUID.fromString(id))).isZero();

        // Out-of-range values are clamped before storage.
        b.respond("/metrics", 200, "{\"cpu_usage\":150,\"memory_usage\":40,\"response_time_ms\":10,"
                + "\"active_requests\":1,\"error_rate\":2.5}");
        pollNow(token, site);
        ServerMetricLog log = metricLogs.findFirstByBackendServerIdOrderByRecordedAtDesc(UUID.fromString(id))
                .orElseThrow();
        assertThat(log.getCpuUsage()).isEqualTo(100.0);
        assertThat(log.getErrorRate()).isEqualTo(1.0);
    }

    // ------------------------------------------------------------------ ml-engine fallback

    @Test
    void mlEngineErrorOrTimeoutFallsBackToLocalScoring() throws Exception {
        String token = register();
        String site = createWebsite(token);
        addServer(token, site, "Server-1", backend(10, 30, 40, 1, 0.0));
        addServer(token, site, "Server-2", backend(60, 30, 400, 1, 0.0));
        addServer(token, site, "Server-3", backend(95, 30, 40, 1, 0.0));

        ML.respond("/score", 500, "{\"detail\":\"boom\"}");
        JsonNode res = pollNow(token, site)
                .andExpect(jsonPath("$.cycle.scoringSource").value("FALLBACK"))
                .andExpect(jsonPath("$.cycle.modelVersion").value("gateway-fallback-1"))
                .andReturn().getResponse().getContentAsString().transform(this::readTree);
        double a = res.at("/latest/servers/0/aiScore").asDouble();
        double b = res.at("/latest/servers/1/aiScore").asDouble();
        double c = res.at("/latest/servers/2/aiScore").asDouble();
        assertThat(a).isGreaterThan(b).isGreaterThan(c);
        assertThat(c).isGreaterThan(0).isLessThan(10); // 95 % CPU is heavily penalized

        ML.respond("/score", new FakeHttpServer.Response(200, "{}", 2500)); // > 1500 ms timeout
        pollNow(token, site).andExpect(jsonPath("$.cycle.scoringSource").value("FALLBACK"));

        healthyMl();
        pollNow(token, site).andExpect(jsonPath("$.cycle.scoringSource").value("ML_ENGINE"));
    }

    // ------------------------------------------------------------------ triggers

    @Test
    void hundredRoutedRequestsTriggerACycle() throws Exception {
        String token = register();
        String site = createWebsite(token);
        FakeHttpServer b = FakeHttpServer.backend(20, 30, 50, 1, 0.0);
        backends.add(b);
        addServer(token, site, "Server-1", b.url());
        UUID websiteId = UUID.fromString(site);

        for (int i = 0; i < 99; i++) {
            coordinator.recordRoutedRequest(websiteId);
        }
        Thread.sleep(300);
        assertThat(b.hits("/health")).isZero();
        assertThat(coordinator.pendingRequestCount(websiteId)).isEqualTo(99);

        coordinator.recordRoutedRequest(websiteId); // 100th
        // The cycle runs asynchronously: wait until its score is committed, not just until probes happened.
        await(() -> servers.findAllByWebsiteIdOrderByServerNameAsc(websiteId).get(0).getAiScore() == 80.0);
        assertThat(b.hits("/health")).isEqualTo(1);
        assertThat(b.hits("/metrics")).isEqualTo(1);
        assertThat(coordinator.pendingRequestCount(websiteId)).isZero();
        assertServer(token, site, 0, "HEALTHY", 0);
    }

    @Test
    void concurrentRoutedRequestsTriggerOneCyclePerHundred() throws Exception {
        String token = register();
        String site = createWebsite(token);
        FakeHttpServer b = FakeHttpServer.backend(20, 30, 50, 1, 0.0);
        backends.add(b);
        addServer(token, site, "Server-1", b.url());
        UUID websiteId = UUID.fromString(site);

        Thread[] threads = new Thread[4];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = new Thread(() -> {
                for (int i = 0; i < 25; i++) {
                    coordinator.recordRoutedRequest(websiteId);
                }
            });
            threads[t].start();
        }
        for (Thread t : threads) {
            t.join();
        }
        await(() -> b.hits("/health") == 1);
        Thread.sleep(300);
        assertThat(b.hits("/health")).isEqualTo(1);
    }

    @Test
    void scheduledTickPollsActiveWebsitesOnly() throws Exception {
        String token = register();
        String active = createWebsite(token);
        String inactive = createWebsite(token);
        FakeHttpServer a = FakeHttpServer.backend(20, 30, 50, 1, 0.0);
        FakeHttpServer i = FakeHttpServer.backend(20, 30, 50, 1, 0.0);
        backends.add(a);
        backends.add(i);
        addServer(token, active, "Server-1", a.url());
        addServer(token, inactive, "Server-1", i.url());
        call(token, put("/api/websites/{id}", inactive), "{\"isActive\":false}").andExpect(status().isOk());

        coordinator.scheduledTick();

        assertThat(a.hits("/health")).isEqualTo(1);
        assertThat(i.hits("/health")).isZero();
    }

    // ------------------------------------------------------------------ API rules

    @Test
    void monitoringEndpointsAreTenantScoped() throws Exception {
        String owner = register();
        String intruder = register();
        String site = createWebsite(owner);
        FakeHttpServer b = FakeHttpServer.backend(20, 30, 50, 1, 0.0);
        backends.add(b);
        addServer(owner, site, "Server-1", b.url());

        call(intruder, get("/api/websites/{id}/metrics/latest", site)).andExpect(status().isNotFound());
        call(intruder, get("/api/websites/{id}/metrics/history", site)).andExpect(status().isNotFound());
        call(intruder, post("/api/websites/{id}/poll-now", site)).andExpect(status().isNotFound());
        assertThat(b.hits("/health")).isZero(); // no I/O on someone else's behalf

        mvc.perform(get("/api/websites/{id}/metrics/latest", site)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/websites/{id}/poll-now", site)).andExpect(status().isUnauthorized());
    }

    @Test
    void historyLimitIsValidatedAndApplied() throws Exception {
        String token = register();
        String site = createWebsite(token);
        FakeHttpServer b = FakeHttpServer.backend(10, 30, 50, 1, 0.0);
        backends.add(b);
        addServer(token, site, "Server-1", b.url());
        for (int cpu : new int[]{10, 20, 30}) {
            b.metrics(cpu, 30, 50, 1, 0.0);
            pollNow(token, site);
            Thread.sleep(5); // distinct recordedAt
        }

        call(token, get("/api/websites/{id}/metrics/history?limit=2", site))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.servers[0].samples.length()").value(2))
                .andExpect(jsonPath("$.servers[0].samples[0].cpuUsage").value(20.0))
                .andExpect(jsonPath("$.servers[0].samples[1].cpuUsage").value(30.0));
        call(token, get("/api/websites/{id}/metrics/history?limit=0", site))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.limit").exists());
        call(token, get("/api/websites/{id}/metrics/history?limit=501", site)).andExpect(status().isBadRequest());
        call(token, get("/api/websites/{id}/metrics/history?limit=abc", site)).andExpect(status().isBadRequest());
    }

    @Test
    void retentionJobPrunesLogsOlderThan24Hours() throws Exception {
        String token = register();
        String site = createWebsite(token);
        FakeHttpServer b = FakeHttpServer.backend(10, 30, 50, 1, 0.0);
        backends.add(b);
        UUID id = UUID.fromString(addServer(token, site, "Server-1", b.url()));
        pollNow(token, site); // one fresh row

        ServerMetricLog old = new ServerMetricLog();
        old.setBackendServer(servers.getReferenceById(id));
        old.setCpuUsage(99.0);
        old.setRecordedAt(Instant.now().minus(25, ChronoUnit.HOURS));
        metricLogs.saveAndFlush(old);
        assertThat(metricLogs.countByBackendServerId(id)).isEqualTo(2);

        assertThat(retentionJob.prune()).isGreaterThanOrEqualTo(1);
        assertThat(metricLogs.countByBackendServerId(id)).isEqualTo(1);
        assertThat(metricLogs.findFirstByBackendServerIdOrderByRecordedAtDesc(id).orElseThrow().getCpuUsage())
                .isEqualTo(10.0);
    }

    @Test
    void emptyPoolPollsCleanly() throws Exception {
        String token = register();
        String site = createWebsite(token);
        pollNow(token, site)
                .andExpect(jsonPath("$.cycle.serversPolled").value(0))
                .andExpect(jsonPath("$.cycle.scoringSource").value(nullValue()))
                .andExpect(jsonPath("$.latest.servers.length()").value(0));
    }

    // ------------------------------------------------------------------ helpers

    /** Fake ml-engine: score = 100 - cpu (0 if unroutable, current score if no metrics). */
    private static void healthyMl() {
        ML.respond("/score", body -> {
            try {
                JsonNode req = MAPPER.readTree(body);
                ObjectNode res = MAPPER.createObjectNode();
                res.put("request_id", req.get("request_id").asText());
                res.put("website_id", req.get("website_id").asText());
                res.put("model_version", "fake-ml-1");
                res.put("scored_at", Instant.now().toString());
                ArrayNode scores = res.putArray("scores");
                for (JsonNode s : req.get("servers")) {
                    String st = s.get("status").asText();
                    boolean down = st.equals("DOWN") || st.equals("CIRCUIT_OPEN");
                    double score = down ? 0.0 : s.hasNonNull("metrics")
                            ? 100.0 - s.get("metrics").get("cpu_usage").asDouble()
                            : s.get("current_score").asDouble();
                    ObjectNode o = scores.addObject();
                    o.put("server_id", s.get("server_id").asText());
                    o.put("score", score);
                    o.put("weight", 0.0);
                    o.put("recommended_status", down ? st : "HEALTHY");
                    o.put("reason", "fake");
                }
                return FakeHttpServer.Response.json(MAPPER.writeValueAsString(res));
            } catch (Exception e) {
                return new FakeHttpServer.Response(500, "{}", 0);
            }
        });
    }

    private String backend(double cpu, double mem, double latency, int active, double err) {
        FakeHttpServer b = FakeHttpServer.backend(cpu, mem, latency, active, err);
        backends.add(b);
        return b.url();
    }

    private ResultActions assertServer(String token, String site, int index, String status, int failures)
            throws Exception {
        return call(token, get("/api/websites/{id}/metrics/latest", site))
                .andExpect(jsonPath("$.servers[" + index + "].status").value(status))
                .andExpect(jsonPath("$.servers[" + index + "].consecutiveFailures").value(failures));
    }

    private ResultActions pollNow(String token, String site) throws Exception {
        return call(token, post("/api/websites/{id}/poll-now", site)).andExpect(status().isOk());
    }

    private String register() throws Exception {
        String email = "mon-" + UUID.randomUUID() + "@example.com";
        return readTree(mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"T\",\"email\":\"" + email + "\",\"password\":\"password123\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
                .get("accessToken").asText();
    }

    private String createWebsite(String token) throws Exception {
        String host = "mon-" + UUID.randomUUID().toString().substring(0, 8) + ".local";
        return readTree(call(token, post("/api/websites"), "{\"name\":\"sample_clg\",\"domainHost\":\"" + host + "\"}")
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

    private static String last(List<String> list) {
        return list.get(list.size() - 1);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("condition not met within 5 s");
            }
            Thread.sleep(25);
        }
    }
}
