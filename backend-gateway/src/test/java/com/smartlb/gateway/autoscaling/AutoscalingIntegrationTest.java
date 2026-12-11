package com.smartlb.gateway.autoscaling;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.smartlb.gateway.config.LifecycleSchemaUpgrade;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.monitoring.MetricCollectionCoordinator;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.support.FakeHttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Autoscaling end to end through the gateway: real HTTP fake backends (with {@code /lifecycle/*} hooks), a fake
 * ml-engine whose {@code /predict-scale} policy is scripted per test from the request it receives, and the real
 * {@link AutoscalingService} / {@link ServerLifecycleService}. The decision maths itself is covered by ml-engine's
 * {@code tests/test_autoscaler.py}; these tests prove the gateway feeds it the right inputs and applies its decisions
 * gracefully (drain, pause, wake, cooldown, logs, routing).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AutoscalingIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final FakeHttpServer ML = FakeHttpServer.start();
    /** The scripted /predict-scale policy: request -> response body. */
    private static final AtomicReference<Function<JsonNode, ObjectNode>> POLICY = new AtomicReference<>();

    static {
        ML.respond("/score", body -> FakeHttpServer.Response.json(scoreByCpu(body)));
        ML.respond("/predict-scale", body -> {
            try {
                return FakeHttpServer.Response.json(POLICY.get().apply(MAPPER.readTree(body)).toString());
            } catch (Exception e) {
                return new FakeHttpServer.Response(500, "{}", 0);
            }
        });
        POLICY.set(AutoscalingIntegrationTest::hold);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("smartlb.ml-engine.base-url", ML::url);
        r.add("spring.datasource.url",
                () -> "jdbc:h2:mem:autoscaling-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        r.add("smartlb.autoscaling.scale-up-settle", () -> "0s");
        r.add("smartlb.docker.start-timeout", () -> "3s");
        r.add("smartlb.docker.health-poll-interval", () -> "100ms");
    }

    @Autowired MockMvc mvc;
    @Autowired AutoscalingService autoscaling;
    @Autowired MetricCollectionCoordinator coordinator;
    @Autowired BackendServerRepository servers;
    @Autowired LifecycleSchemaUpgrade schemaUpgrade;
    @Autowired JdbcTemplate jdbc;
    /** Real name policy; docker stop/start are stubbed per test (no Docker daemon in CI). */
    @SpyBean DockerLifecycleClient docker;

    private final List<FakeHttpServer> backends = new ArrayList<>();

    @AfterEach
    void tearDown() {
        backends.forEach(FakeHttpServer::close);
        POLICY.set(AutoscalingIntegrationTest::hold);
    }

    @AfterAll
    static void stopMl() {
        ML.close();
    }

    // ================================================================== scenario 1: 5 -> 3 at low load

    @Test
    void scalesDownFromFiveToThreeUnderSustainedLowLoad() throws Exception {
        Pool pool = pool(5, i -> backend(15 + i, 30));
        pollNow(pool);
        configure(pool, true, 3, 5, 0);
        POLICY.set(AutoscalingIntegrationTest::lowLoadScaleDown);
        autoscaling.seedRps(UUID.fromString(pool.site), Collections.nCopies(12, 4.0));

        for (int round = 0; round < 4; round++) {
            evaluate(pool);
        }

        Map<String, ServerStatus> st = statuses(pool);
        assertThat(st.values().stream().filter(ServerStatus::isRoutable).count()).isEqualTo(3);
        assertThat(st.values().stream().filter(s -> s == ServerStatus.PAUSED).count()).isEqualTo(2);
        // The fake model drains the lowest-scored server first (Server-5 has the highest CPU, so the lowest score).
        assertThat(st.get("Server-5")).isEqualTo(ServerStatus.PAUSED);
        assertThat(st.get("Server-4")).isEqualTo(ServerStatus.PAUSED);
        assertThat(pool.backend("Server-5").hits("/lifecycle/pause")).isEqualTo(1);
        assertThat(pool.backend("Server-1").hits("/lifecycle/pause")).isZero();

        // What ml-engine received follows CONTRACTS.md §7.
        JsonNode req = MAPPER.readTree(last(ML.requestBodies("/predict-scale")));
        assertThat(req.get("website_id").asText()).isEqualTo(pool.site);
        assertThat(req.get("min_active_servers").asInt()).isEqualTo(3);
        assertThat(req.get("max_active_servers").asInt()).isEqualTo(5);
        assertThat(req.get("rps_history").size()).isEqualTo(12);
        assertThat(req.get("sample_interval_seconds").asDouble()).isEqualTo(5.0);
        assertThat(req.get("topology_changed_at").isNull()).isFalse();
        JsonNode s1 = find(req.get("servers"), "Server-1");
        assertThat(s1.get("status").asText()).isEqualTo("HEALTHY");
        assertThat(s1.get("metrics").get("cpu_usage").asDouble()).isEqualTo(16.0);
        assertThat(s1.get("history").size()).isGreaterThanOrEqualTo(1);
        assertThat(s1.get("baseline_response_time_ms").asDouble()).isEqualTo(30.0);
        assertThat(find(req.get("servers"), "Server-5").get("status").asText()).isEqualTo("PAUSED");

        // Paused servers: no traffic, no probes, score 0, not sent to /score.
        int healthHits = pool.backend("Server-5").hits("/health");
        int scoreCalls = ML.hits("/score");
        pollNow(pool);
        assertThat(pool.backend("Server-5").hits("/health")).isEqualTo(healthHits);
        assertThat(ML.hits("/score")).isEqualTo(scoreCalls + 1);
        JsonNode scoreReq = MAPPER.readTree(last(ML.requestBodies("/score")));
        assertThat(scoreReq.get("servers").size()).isEqualTo(3);
        call(pool.token, get("/api/websites/{id}", pool.site))
                .andExpect(jsonPath("$.servers[4].status").value("PAUSED"))
                .andExpect(jsonPath("$.servers[4].aiScore").value(0.0))
                .andExpect(jsonPath("$.autoscalingEnabled").value(true));
        for (int i = 0; i < 30; i++) {
            mvc.perform(get("/").header("Host", pool.host)).andExpect(status().isOk());
        }
        assertThat(pool.backend("Server-4").hits("/") + pool.backend("Server-5").hits("/")).isZero();

        // Timeline, newest first.
        call(pool.token, get("/api/websites/{id}/scaling-events", pool.site))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].action").value("SCALE_DOWN"))
                .andExpect(jsonPath("$[0].serverName").value("Server-4"))
                .andExpect(jsonPath("$[0].reason").value("EXCESS_CAPACITY_SCALE_DOWN"))
                .andExpect(jsonPath("$[0].trigger").value("AUTOSCALER"))
                .andExpect(jsonPath("$[0].resultingStatus").value("PAUSED"))
                .andExpect(jsonPath("$[0].currentSaturation").value(0.12))
                .andExpect(jsonPath("$[0].predictedSaturation").value(0.11))
                .andExpect(jsonPath("$[0].predictedRps").value(4.0))
                .andExpect(jsonPath("$[1].serverName").value("Server-5"));
        call(pool.token, get("/api/websites/{id}/autoscaling", pool.site))
                .andExpect(jsonPath("$.activeServers").value(3))
                .andExpect(jsonPath("$.pausedServers").value(2))
                .andExpect(jsonPath("$.lastDecision.action").value("HOLD"))
                .andExpect(jsonPath("$.lastDecision.source").value("ML_ENGINE"))
                .andExpect(jsonPath("$.lastDecision.currentSaturation").value(0.12))
                .andExpect(jsonPath("$.rpsHistory.length()").value(12));
    }

    @Test
    void cooldownSpacesScaleDownsButNotScaleUps() throws Exception {
        Pool pool = pool(4, i -> backend(15 + i, 30));
        pollNow(pool);
        configure(pool, true, 1, 5, 60);
        POLICY.set(AutoscalingIntegrationTest::lowLoadScaleDown);

        assertThat(evaluate(pool).outcome()).isEqualTo("APPLIED");
        AutoscalingDecision second = evaluate(pool);
        assertThat(second.action()).isEqualTo("SCALE_DOWN");
        assertThat(second.outcome()).isEqualTo("COOLDOWN");
        assertThat(statuses(pool).values().stream().filter(ServerStatus::isRoutable).count()).isEqualTo(3);
        call(pool.token, get("/api/websites/{id}/autoscaling", pool.site))
                .andExpect(jsonPath("$.cooldownRemainingSeconds").value(org.hamcrest.Matchers.greaterThan(50)));

        POLICY.set(req -> wakePaused(req, 1, "PREDICTIVE_SURGE"));
        assertThat(evaluate(pool).outcome()).isEqualTo("APPLIED"); // scale-up ignores the cooldown
        assertThat(statuses(pool).values().stream().filter(ServerStatus::isRoutable).count()).isEqualTo(4);
    }

    // ================================================================== scenario 2: knee at moderate CPU

    @Test
    void scalesUpOnLatencyKneeWithModerateCpu() throws Exception {
        Pool pool = pool(5, i -> backend(50 + i, 40));
        pollNow(pool);
        configure(pool, true, 2, 5, 25);
        pause(pool, "Server-4").andExpect(status().isOk());
        pause(pool, "Server-5").andExpect(status().isOk());

        // Load arrives: latency x10 and 30 requests in flight on every active server, CPU still ~50 %.
        for (String name : List.of("Server-1", "Server-2", "Server-3")) {
            pool.backend(name).metrics(50, 45, 400, 30, 0.0);
        }
        pollNow(pool);
        POLICY.set(AutoscalingIntegrationTest::kneePolicy);
        AutoscalingDecision d = evaluate(pool);

        assertThat(d.action()).isEqualTo("SCALE_UP");
        assertThat(d.reason()).isEqualTo("SATURATION_KNEE_SCALE_UP");
        assertThat(d.outcome()).isEqualTo("APPLIED");
        assertThat(d.targetServerNames()).containsExactly("Server-4");
        Map<String, ServerStatus> st = statuses(pool);
        assertThat(st.get("Server-4")).isEqualTo(ServerStatus.HEALTHY);
        assertThat(st.get("Server-5")).isEqualTo(ServerStatus.PAUSED);
        assertThat(pool.backend("Server-4").hits("/lifecycle/resume")).isEqualTo(1);
        assertThat(servers.findById(UUID.fromString(pool.ids.get("Server-4"))).orElseThrow().getAiScore())
                .isEqualTo(50.0);

        JsonNode req = MAPPER.readTree(last(ML.requestBodies("/predict-scale")));
        JsonNode s1 = find(req.get("servers"), "Server-1");
        assertThat(s1.get("metrics").get("cpu_usage").asDouble()).isLessThan(55.0);
        assertThat(s1.get("metrics").get("response_time_ms").asDouble()).isGreaterThan(200.0);
        assertThat(s1.get("baseline_response_time_ms").asDouble()).isEqualTo(40.0);

        // The woken server takes traffic again right away.
        for (int i = 0; i < 40; i++) {
            mvc.perform(get("/").header("Host", pool.host)).andExpect(status().isOk());
        }
        assertThat(pool.backend("Server-4").hits("/")).isPositive();
        call(pool.token, get("/api/websites/{id}/scaling-events", pool.site))
                .andExpect(jsonPath("$[0].action").value("SCALE_UP"))
                .andExpect(jsonPath("$[0].reason").value("SATURATION_KNEE_SCALE_UP"))
                .andExpect(jsonPath("$[0].resultingStatus").value("HEALTHY"))
                .andExpect(jsonPath("$[1].trigger").value("MANUAL"));
    }

    // ================================================================== scenario 2b: a degraded server below the knee

    @Test
    void degradedActiveServerWakesPausedServerEvenWhenPoolSaturationIsLow() throws Exception {
        Pool pool = pool(5, i -> backend(15 + i, 30));
        pollNow(pool);
        configure(pool, true, 1, 5, 0);
        for (String name : List.of("Server-3", "Server-4", "Server-5")) {
            pause(pool, name).andExpect(status().isOk());
        }

        // Server-2 is pinned at 99 % CPU and goes DEGRADED; the model still says HOLD (pool saturation 12 %).
        pool.backend("Server-2").metrics(99, 45, 60, 4, 0.0);
        for (int i = 0; i < 5 && statuses(pool).get("Server-2") != ServerStatus.DEGRADED; i++) {
            pollNow(pool);
        }
        assertThat(statuses(pool).get("Server-2")).isEqualTo(ServerStatus.DEGRADED);
        POLICY.set(AutoscalingIntegrationTest::hold);

        AutoscalingDecision d = evaluate(pool);
        assertThat(d.action()).isEqualTo("SCALE_UP");
        assertThat(d.reason()).isEqualTo("DEGRADED_SERVER_SCALE_UP");
        assertThat(d.outcome()).isEqualTo("APPLIED");
        assertThat(d.currentSaturation()).isLessThan(0.5);
        assertThat(d.targetServerNames()).containsExactly("Server-3"); // one step, first paused by name
        assertThat(d.explanation()).contains("Server-2 is DEGRADED");
        Map<String, ServerStatus> st = statuses(pool);
        assertThat(st.get("Server-3")).isEqualTo(ServerStatus.HEALTHY);
        assertThat(st.get("Server-4")).isEqualTo(ServerStatus.PAUSED);
        assertThat(pool.backend("Server-3").hits("/lifecycle/resume")).isEqualTo(1);
        call(pool.token, get("/api/websites/{id}/scaling-events", pool.site))
                .andExpect(jsonPath("$[0].action").value("SCALE_UP"))
                .andExpect(jsonPath("$[0].serverName").value("Server-3"))
                .andExpect(jsonPath("$[0].reason").value("DEGRADED_SERVER_SCALE_UP"))
                .andExpect(jsonPath("$[0].trigger").value("AUTOSCALER"));

        // Still degraded: the next step waits for cooldownSeconds (no thrashing)...
        configure(pool, true, 1, 5, 60);
        AutoscalingDecision cooling = evaluate(pool);
        assertThat(cooling.action()).isEqualTo("SCALE_UP");
        assertThat(cooling.outcome()).isEqualTo("COOLDOWN");
        assertThat(statuses(pool).get("Server-4")).isEqualTo(ServerStatus.PAUSED);

        // ...never exceeds maxActiveServers...
        configure(pool, true, 1, 3, 0);
        assertThat(evaluate(pool).action()).isEqualTo("HOLD");
        assertThat(statuses(pool).get("Server-4")).isEqualTo(ServerStatus.PAUSED);

        // ...and still works with ml-engine down (the fallback alone would never scale on load).
        configure(pool, true, 1, 5, 0);
        POLICY.set(req -> {
            throw new IllegalStateException("ml-engine down");
        });
        AutoscalingDecision fallback = evaluate(pool);
        assertThat(fallback.source()).isEqualTo("FALLBACK");
        assertThat(fallback.reason()).isEqualTo("DEGRADED_SERVER_SCALE_UP");
        assertThat(fallback.outcome()).isEqualTo("APPLIED");
        assertThat(statuses(pool).get("Server-4")).isEqualTo(ServerStatus.HEALTHY);
        assertThat(statuses(pool).get("Server-5")).isEqualTo(ServerStatus.PAUSED);
    }

    @Test
    void gatewayInFlightRequestsAreReportedAsRequestPressure() {
        Instant at = Instant.now();
        var reported = new com.smartlb.gateway.contract.ScoreRequest.Metrics(10.0, 20.0, 35.0, 1, 0.0, at);
        // The backend says 1 in flight but the gateway has 12 outstanding on it: ml-engine sees 12.
        assertThat(AutoscalingService.withGatewayInFlight(reported, 12).activeRequests()).isEqualTo(12);
        assertThat(AutoscalingService.withGatewayInFlight(reported, 12).responseTimeMs()).isEqualTo(35.0);
        assertThat(AutoscalingService.withGatewayInFlight(reported, 0)).isSameAs(reported);
        var unknown = new com.smartlb.gateway.contract.ScoreRequest.Metrics(10.0, 20.0, 35.0, null, 0.0, at);
        assertThat(AutoscalingService.withGatewayInFlight(unknown, 3).activeRequests()).isEqualTo(3);
    }

    // ================================================================== scenario 3: Seasonal Sale pre-warm

    @Test
    void preWarmsPausedServersBeforeAScheduledSeasonalSale() throws Exception {
        Pool pool = pool(5, i -> backend(12 + i, 30));
        pollNow(pool);
        configure(pool, true, 2, 5, 25);
        for (String name : List.of("Server-3", "Server-4", "Server-5")) {
            pause(pool, name).andExpect(status().isOk());
        }
        POLICY.set(AutoscalingIntegrationTest::eventPolicy);
        assertThat(evaluate(pool).action()).isEqualTo("HOLD"); // nothing scheduled yet

        Instant start = Instant.now().plus(10, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        String event = readTree(call(pool.token, post("/api/websites/{id}/traffic-events", pool.site), """
                {"eventName":"Seasonal Sale","startTime":"%s","endTime":"%s","preWarmMinutes":15,
                 "targetMinServers":4,"expectedTrafficMultiplier":3.0}"""
                .formatted(start, start.plus(2, ChronoUnit.HOURS)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.phase").value("PRE_WARMING"))
                .andReturn().getResponse().getContentAsString()).get("id").asText();

        AutoscalingDecision d = evaluate(pool);
        assertThat(d.reason()).isEqualTo("PREDICTIVE_SCHEDULED_EVENT");
        assertThat(d.activeEvent()).isEqualTo("Seasonal Sale");
        assertThat(d.targetServerNames()).containsExactly("Server-3", "Server-4");
        Map<String, ServerStatus> st = statuses(pool);
        assertThat(st.values().stream().filter(ServerStatus::isRoutable).count()).isEqualTo(4);
        assertThat(st.get("Server-5")).isEqualTo(ServerStatus.PAUSED);

        JsonNode ev = MAPPER.readTree(last(ML.requestBodies("/predict-scale"))).get("scheduled_events").get(0);
        assertThat(ev.get("event_name").asText()).isEqualTo("Seasonal Sale");
        assertThat(ev.get("start_time").asText()).isEqualTo(start.toString());
        assertThat(ev.get("pre_warm_minutes").asInt()).isEqualTo(15);
        assertThat(ev.get("target_min_servers").asInt()).isEqualTo(4);
        assertThat(ev.get("expected_traffic_multiplier").asDouble()).isEqualTo(3.0);

        call(pool.token, get("/api/websites/{id}/traffic-events", pool.site))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].eventName").value("Seasonal Sale"));
        call(pool.token, delete("/api/websites/{id}/traffic-events/{e}", pool.site, event))
                .andExpect(status().isNoContent());
        call(pool.token, get("/api/websites/{id}/traffic-events", pool.site)).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void mlEngineDownFallsBackToPolicyAndEventFloorsOnly() throws Exception {
        Pool pool = pool(3, i -> backend(12 + i, 30));
        pollNow(pool);
        configure(pool, true, 2, 5, 0);
        pause(pool, "Server-2").andExpect(status().isOk());
        pause(pool, "Server-3").andExpect(status().isOk());
        POLICY.set(req -> {
            throw new IllegalStateException("ml-engine down");
        });

        AutoscalingDecision d = evaluate(pool);
        assertThat(d.source()).isEqualTo("FALLBACK");
        assertThat(d.reason()).isEqualTo("POLICY_MIN_ACTIVE_SERVERS");
        assertThat(d.targetServerNames()).containsExactly("Server-2");
        assertThat(evaluate(pool).action()).isEqualTo("HOLD"); // never scales on load without the model
        assertThat(statuses(pool).get("Server-3")).isEqualTo(ServerStatus.PAUSED);
    }

    // ================================================================== lifecycle details

    @Test
    void drainWaitsForInFlightRequestsBeforePausing() throws Exception {
        Pool pool = pool(2, i -> backend(10 + i, 30));
        FakeHttpServer slow = pool.backend("Server-2");
        slow.respond("*", new FakeHttpServer.Response(200, "{\"page\":true}", 1200));
        pool.backend("Server-1").respond("*", new FakeHttpServer.Response(200, "{\"page\":true}", 1200));

        // Fire a slow request, then pause whichever server took it.
        CompletableFuture<String> inFlight = CompletableFuture.supplyAsync(() -> {
            try {
                return mvc.perform(get("/slow").header("Host", pool.host)).andReturn().getResponse()
                        .getHeader("X-SmartLB-Target-Server") + ":" + 200;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        Thread.sleep(300);
        String target = pool.backend("Server-1").hits("/slow") > 0 ? "Server-1" : "Server-2";
        long t0 = System.nanoTime();
        pause(pool, target).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAUSED"));
        long waitedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(inFlight.get()).isEqualTo(target + ":200"); // the request finished normally
        assertThat(waitedMs).isGreaterThan(400).isLessThan(3000); // waited for it, well inside the 3 s timeout
    }

    @Test
    void manualPauseAndWakeWithGuards() throws Exception {
        Pool pool = pool(2, i -> backend(10 + i, 30));
        pool.backend("Server-2").respond("/lifecycle/pause", 404, "{}"); // standard server: no hooks

        pause(pool, "Server-2").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAUSED"));
        pause(pool, "Server-2").andExpect(status().isConflict());
        pause(pool, "Server-1").andExpect(status().isConflict()); // last routable server
        call(pool.token, post("/api/websites/{id}/servers/{s}/wake", pool.site, pool.ids.get("Server-1")))
                .andExpect(status().isConflict());

        // Wake: health check fails -> circuit open, the breaker's recovery probe takes over.
        pool.backend("Server-2").respond("/health", 503, "{}");
        call(pool.token, post("/api/websites/{id}/servers/{s}/wake", pool.site, pool.ids.get("Server-2")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CIRCUIT_OPEN"));
        pool.backend("Server-2").respond("/health", 200, "{}");
        pollNow(pool);
        assertThat(statuses(pool).get("Server-2")).isEqualTo(ServerStatus.HEALTHY);

        // Another tenant cannot touch it.
        String other = register();
        call(other, post("/api/websites/{id}/servers/{s}/pause", pool.site, pool.ids.get("Server-2")))
                .andExpect(status().isNotFound());
        call(other, get("/api/websites/{id}/scaling-events", pool.site)).andExpect(status().isNotFound());
        call(other, get("/api/websites/{id}/traffic-events", pool.site)).andExpect(status().isNotFound());
    }

    // ================================================================== Docker container lifecycle

    @Test
    void containerBackedServerIsStoppedOnScaleDownAndStartedOnScaleUp() throws Exception {
        Pool pool = pool(3, i -> backend(10 + i, 30));
        FakeHttpServer s3 = pool.backend("Server-3");
        call(pool.token, put("/api/websites/{id}/servers/{s}", pool.site, pool.ids.get("Server-3")),
                "{\"containerName\":\"smartlb-server-3\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.containerName").value("smartlb-server-3"));
        doAnswer(inv -> { // the stopped container stops answering
            s3.respond("/health", 503, "{}");
            return true;
        }).when(docker).stopContainer("smartlb-server-3");
        doAnswer(inv -> { // the started container boots, then passes /health ~400 ms later
            CompletableFuture.runAsync(() -> s3.respond("/health", 200, "{}"),
                    CompletableFuture.delayedExecutor(400, java.util.concurrent.TimeUnit.MILLISECONDS));
            return true;
        }).when(docker).startContainer("smartlb-server-3");

        pollNow(pool);
        configure(pool, true, 2, 3, 0);
        POLICY.set(AutoscalingIntegrationTest::lowLoadScaleDown); // Server-3 has the highest CPU, lowest score
        assertThat(evaluate(pool).outcome()).isEqualTo("APPLIED");
        assertThat(statuses(pool).get("Server-3")).isEqualTo(ServerStatus.PAUSED);
        verify(docker).stopContainer("smartlb-server-3");
        assertThat(s3.hits("/lifecycle/pause")).isZero(); // Docker replaces the HTTP hook
        assertThat(servers.findById(UUID.fromString(pool.ids.get("Server-3"))).orElseThrow().getAiScore()).isZero();

        pollNow(pool); // a stopped container is skipped by the poller, not marked DOWN / CIRCUIT_OPEN
        assertThat(statuses(pool).get("Server-3")).isEqualTo(ServerStatus.PAUSED);

        POLICY.set(req -> wakePaused(req, 1, "PREDICTED_SATURATION"));
        assertThat(evaluate(pool).outcome()).isEqualTo("APPLIED");
        verify(docker).startContainer("smartlb-server-3");
        assertThat(s3.hits("/lifecycle/resume")).isZero();
        assertThat(statuses(pool).get("Server-3")).isEqualTo(ServerStatus.HEALTHY); // waited for /health 200

        // A server without a container keeps the HTTP hooks.
        pause(pool, "Server-2").andExpect(status().isOk());
        assertThat(pool.backend("Server-2").hits("/lifecycle/pause")).isEqualTo(1);
        verify(docker, never()).stopContainer(org.mockito.ArgumentMatchers.argThat(n -> !n.equals("smartlb-server-3")));
    }

    @Test
    void failedContainerStartLeavesServerPaused() throws Exception {
        Pool pool = pool(2, i -> backend(10 + i, 30));
        call(pool.token, put("/api/websites/{id}/servers/{s}", pool.site, pool.ids.get("Server-2")),
                "{\"containerName\":\"smartlb-server-2\"}").andExpect(status().isOk());
        doReturn(true).when(docker).stopContainer(anyString());
        doReturn(false).when(docker).startContainer(anyString());

        pause(pool, "Server-2").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAUSED"));
        call(pool.token, post("/api/websites/{id}/servers/{s}/wake", pool.site, pool.ids.get("Server-2")))
                .andExpect(status().isBadGateway());
        assertThat(statuses(pool).get("Server-2")).isEqualTo(ServerStatus.PAUSED);
    }

    @Test
    void containerNameIsValidatedAndClearable() throws Exception {
        Pool pool = pool(1, i -> backend(10 + i, 30));
        String server = pool.ids.get("Server-1");
        for (String bad : List.of("postgres", "smartlb-gateway", "smartlb-server-1; rm -rf /", "-smartlb-server-1")) {
            call(pool.token, put("/api/websites/{id}/servers/{s}", pool.site, server),
                    MAPPER.writeValueAsString(Map.of("containerName", bad)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fieldErrors.containerName").exists());
        }
        call(pool.token, put("/api/websites/{id}/servers/{s}", pool.site, server),
                "{\"containerName\":\"  smartlb-server-1 \"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.containerName").value("smartlb-server-1"));
        call(pool.token, put("/api/websites/{id}/servers/{s}", pool.site, server), "{\"serverName\":\"S1\"}")
                .andExpect(jsonPath("$.containerName").value("smartlb-server-1")); // omitted: unchanged
        call(pool.token, put("/api/websites/{id}/servers/{s}", pool.site, server), "{\"containerName\":\"\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.containerName").doesNotExist());
    }

    @Test
    void autoscalingSettingsAndEventValidation() throws Exception {
        Pool pool = pool(1, i -> backend(10 + i, 30));
        call(pool.token, get("/api/websites/{id}", pool.site))
                .andExpect(jsonPath("$.autoscalingEnabled").value(false))
                .andExpect(jsonPath("$.minActiveServers").value(2))
                .andExpect(jsonPath("$.maxActiveServers").value(5))
                .andExpect(jsonPath("$.cooldownSeconds").value(25));
        call(pool.token, put("/api/websites/{id}", pool.site), "{\"minActiveServers\":6}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.minActiveServers").exists());
        call(pool.token, put("/api/websites/{id}", pool.site), "{\"maxActiveServers\":0}")
                .andExpect(status().isBadRequest());
        call(pool.token, put("/api/websites/{id}", pool.site),
                "{\"autoscalingEnabled\":true,\"minActiveServers\":1,\"maxActiveServers\":3,\"cooldownSeconds\":10}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.autoscalingEnabled").value(true))
                .andExpect(jsonPath("$.maxActiveServers").value(3));
        call(pool.token, get("/api/websites", pool.site))
                .andExpect(jsonPath("$[0].autoscalingEnabled").value(true));

        Instant now = Instant.now();
        call(pool.token, post("/api/websites/{id}/traffic-events", pool.site),
                "{\"eventName\":\"x\",\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(now.plusSeconds(60), now))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors.endTime").exists());
        call(pool.token, post("/api/websites/{id}/traffic-events", pool.site),
                "{\"eventName\":\"\",\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(now, now.plusSeconds(60)))
                .andExpect(status().isBadRequest());
        call(pool.token, post("/api/websites/{id}/traffic-events", pool.site),
                "{\"eventName\":\"Results day\",\"startTime\":\"%s\",\"endTime\":\"%s\"}"
                        .formatted(now.minusSeconds(60), now.plusSeconds(600)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.phase").value("ACTIVE"))
                .andExpect(jsonPath("$.preWarmMinutes").value(15))
                .andExpect(jsonPath("$.targetMinServers").value(1));

        // Deleting the website removes its events and logs too.
        call(pool.token, delete("/api/websites/{id}", pool.site)).andExpect(status().isNoContent());
    }

    @Test
    void disabledWebsitesAreNeverEvaluated() throws Exception {
        Pool pool = pool(2, i -> backend(10 + i, 30));
        int calls = ML.hits("/predict-scale");
        pollNow(pool);
        assertThat(autoscaling.evaluate(UUID.fromString(pool.site))).isEmpty();
        assertThat(ML.hits("/predict-scale")).isEqualTo(calls);
        call(pool.token, get("/api/websites/{id}/autoscaling", pool.site))
                .andExpect(jsonPath("$.autoscalingEnabled").value(false))
                .andExpect(jsonPath("$.lastDecision").doesNotExist());
    }

    @Test
    void pollCycleRunsTheAutoscalerWhenEnabled() throws Exception {
        Pool pool = pool(2, i -> backend(10 + i, 30));
        configure(pool, true, 1, 2, 0);
        int calls = ML.hits("/predict-scale");
        pollNow(pool);
        assertThat(ML.hits("/predict-scale")).isEqualTo(calls + 1);
        call(pool.token, get("/api/websites/{id}/autoscaling", pool.site))
                .andExpect(jsonPath("$.lastDecision.action").value("HOLD"))
                .andExpect(jsonPath("$.lastDecision.outcome").value("NO_ACTION"));
    }

    @Test
    void statusColumnsFromOlderSchemasAcceptTheNewStates() throws Exception {
        // A database created before DRAINING / PAUSED: H2 pinned the four old values into an ENUM column.
        jdbc.update("update backend_servers set status = 'HEALTHY' where status in ('PAUSED', 'DRAINING')");
        jdbc.execute("alter table backend_servers alter column status set data type "
                + "enum('CIRCUIT_OPEN', 'DEGRADED', 'DOWN', 'HEALTHY')");
        jdbc.execute("alter table backend_servers add constraint legacy_status_ck "
                + "check (status in ('HEALTHY','DEGRADED','DOWN','CIRCUIT_OPEN'))");

        schemaUpgrade.run(null);

        assertThat(jdbc.queryForObject("select data_type from information_schema.columns where "
                + "lower(table_name) = 'backend_servers' and lower(column_name) = 'status'", String.class))
                .isEqualToIgnoringCase("CHARACTER VARYING");
        assertThat(jdbc.queryForList("select constraint_name from information_schema.table_constraints "
                + "where lower(constraint_name) = 'legacy_status_ck'", String.class)).isEmpty();
        Pool pool = pool(2, i -> backend(10 + i, 30));
        pause(pool, "Server-2").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAUSED"));
    }

    // ================================================================== fake ml-engine policies

    private static ObjectNode decision(String action, List<String> targets, String reason) {
        ObjectNode r = MAPPER.createObjectNode();
        r.put("modelVersion", "fake-autoscaler-1");
        r.put("evaluatedAt", Instant.now().toString());
        r.put("action", action);
        ArrayNode t = r.putArray("targetServerIds");
        targets.forEach(t::add);
        r.put("currentSaturation", 0.12);
        r.put("predictedSaturation", 0.11);
        r.put("predictedRps", 4.0);
        r.put("currentRps", 4.0);
        r.put("confidence", 0.9);
        r.put("reason", reason);
        r.put("explanation", "scripted");
        r.put("kneeSaturation", 0.5);
        r.put("comfortSaturation", 0.2);
        return r;
    }

    private static ObjectNode hold(JsonNode req) {
        return decision("HOLD", List.of(), "STABLE");
    }

    /** Drain the lowest-scored active server while above the minimum. */
    private static ObjectNode lowLoadScaleDown(JsonNode req) {
        List<JsonNode> active = new ArrayList<>();
        req.get("servers").forEach(s -> {
            if (s.get("status").asText().equals("HEALTHY") || s.get("status").asText().equals("DEGRADED")) {
                active.add(s);
            }
        });
        if (active.size() <= req.get("min_active_servers").asInt()) {
            return hold(req);
        }
        JsonNode victim = active.stream().min((a, b) -> Double.compare(a.get("current_score").asDouble(),
                b.get("current_score").asDouble())).orElseThrow();
        return decision("SCALE_DOWN", List.of(victim.get("server_id").asText()), "EXCESS_CAPACITY_SCALE_DOWN");
    }

    private static ObjectNode wakePaused(JsonNode req, int count, String reason) {
        List<String> paused = new ArrayList<>();
        req.get("servers").forEach(s -> {
            if (s.get("status").asText().equals("PAUSED") && paused.size() < count) {
                paused.add(s.get("server_id").asText());
            }
        });
        return paused.isEmpty() ? hold(req) : decision("SCALE_UP", paused, reason);
    }

    /** Knee: any active server with latency far above its baseline. */
    private static ObjectNode kneePolicy(JsonNode req) {
        for (JsonNode s : req.get("servers")) {
            JsonNode m = s.get("metrics");
            if (m != null && !m.isNull() && m.get("response_time_ms").asDouble()
                    > 4 * s.path("baseline_response_time_ms").asDouble(1e9)) {
                return wakePaused(req, 1, "SATURATION_KNEE_SCALE_UP");
            }
        }
        return hold(req);
    }

    /** Event floor: wake paused servers up to the event's target. */
    private static ObjectNode eventPolicy(JsonNode req) {
        JsonNode events = req.get("scheduled_events");
        if (events == null || events.isEmpty()) {
            return hold(req);
        }
        int target = events.get(0).get("target_min_servers").asInt();
        int active = 0;
        for (JsonNode s : req.get("servers")) {
            if (s.get("status").asText().equals("HEALTHY")) {
                active++;
            }
        }
        ObjectNode r = wakePaused(req, Math.max(0, target - active), "PREDICTIVE_SCHEDULED_EVENT");
        r.put("activeEvent", events.get(0).get("event_name").asText());
        return r;
    }

    private static String scoreByCpu(String body) {
        try {
            JsonNode req = MAPPER.readTree(body);
            ObjectNode res = MAPPER.createObjectNode();
            res.put("request_id", req.get("request_id").asText());
            res.put("website_id", req.get("website_id").asText());
            res.put("model_version", "fake-ml-1");
            res.put("scored_at", Instant.now().toString());
            ArrayNode scores = res.putArray("scores");
            for (JsonNode s : req.get("servers")) {
                JsonNode m = s.get("metrics");
                double score = m == null || m.isNull() ? 50.0 : 100.0 - m.get("cpu_usage").asDouble();
                ObjectNode o = scores.addObject();
                o.put("server_id", s.get("server_id").asText());
                o.put("score", score);
                o.put("weight", 0.0);
                // Like ml-engine's scorer: a reachable server at >= 90 % CPU is DEGRADED.
                o.put("recommended_status", m != null && !m.isNull() && m.get("cpu_usage").asDouble() >= 90
                        ? "DEGRADED" : "HEALTHY");
            }
            return res.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ================================================================== helpers

    private final class Pool {
        String token;
        String site;
        String host;
        final Map<String, String> ids = new java.util.LinkedHashMap<>();
        final Map<String, FakeHttpServer> fakes = new java.util.LinkedHashMap<>();

        FakeHttpServer backend(String name) {
            return fakes.get(name);
        }
    }

    /** n servers built by {@code factory(i)}; tests give Server-i CPU {@code base + i}, so Server-1 scores best. */
    private Pool pool(int n, Function<Integer, FakeHttpServer> factory) throws Exception {
        Pool p = new Pool();
        p.token = register();
        p.host = "as-" + UUID.randomUUID().toString().substring(0, 8) + ".local";
        p.site = readTree(call(p.token, post("/api/websites"), "{\"name\":\"sample_clg\",\"domainHost\":\"" + p.host + "\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();
        for (int i = 1; i <= n; i++) {
            FakeHttpServer b = factory.apply(i);
            String name = "Server-" + i;
            p.fakes.put(name, b);
            p.ids.put(name, readTree(call(p.token, post("/api/websites/{id}/servers", p.site),
                    "{\"serverName\":\"" + name + "\",\"baseUrl\":\"" + b.url() + "\"}")
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText());
        }
        return p;
    }

    private FakeHttpServer backend(double cpu, double latency) {
        FakeHttpServer b = FakeHttpServer.backend(cpu, 40, latency, 1, 0.0);
        b.respond("/lifecycle/pause", 200, "{\"paused\":true}");
        b.respond("/lifecycle/resume", 200, "{\"paused\":false}");
        b.respond("*", 200, "{\"page\":true}");
        backends.add(b);
        return b;
    }

    private void configure(Pool p, boolean enabled, int min, int max, int cooldown) throws Exception {
        call(p.token, put("/api/websites/{id}", p.site),
                "{\"autoscalingEnabled\":%s,\"minActiveServers\":%d,\"maxActiveServers\":%d,\"cooldownSeconds\":%d}"
                        .formatted(enabled, min, max, cooldown))
                .andExpect(status().isOk());
    }

    private AutoscalingDecision evaluate(Pool p) {
        UUID id = UUID.fromString(p.site);
        return coordinator.runExclusive(id, () -> autoscaling.evaluate(id)).orElseThrow();
    }

    private void pollNow(Pool p) throws Exception {
        call(p.token, post("/api/websites/{id}/poll-now", p.site)).andExpect(status().isOk());
    }

    private ResultActions pause(Pool p, String name) throws Exception {
        return call(p.token, post("/api/websites/{id}/servers/{s}/pause", p.site, p.ids.get(name)));
    }

    private Map<String, ServerStatus> statuses(Pool p) {
        Map<String, ServerStatus> m = new java.util.TreeMap<>();
        servers.findAllByWebsiteIdOrderByServerNameAsc(UUID.fromString(p.site))
                .forEach(b -> m.put(b.getServerName(), b.getStatus()));
        return m;
    }

    private static JsonNode find(JsonNode servers, String name) {
        for (JsonNode s : servers) {
            if (s.get("server_name").asText().equals(name)) {
                return s;
            }
        }
        throw new AssertionError("no " + name);
    }

    private static String last(List<String> l) {
        return l.get(l.size() - 1);
    }

    private String register() throws Exception {
        String email = "as-" + UUID.randomUUID() + "@example.com";
        return readTree(mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"T\",\"email\":\"" + email + "\",\"password\":\"password123\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
                .get("accessToken").asText();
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

    private static JsonNode readTree(String s) {
        try {
            return MAPPER.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
