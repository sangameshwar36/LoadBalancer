package com.smartlb.gateway.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.Role;
import com.smartlb.gateway.domain.ServerMetricLog;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.CustomerRepository;
import com.smartlb.gateway.repository.ServerMetricLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Platform admin role: seeded account, cross-tenant /api/admin views, and 403 for ordinary customers.
 * Own in-memory database, so the tenants created here never leak into other test classes' counts.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminApiIntegrationTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",
                () -> "jdbc:h2:mem:admin-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    }

    static final String ADMIN_EMAIL = "superadmin@smartlb.local";
    static final String ADMIN_PASSWORD = "AdminChangeMe123!";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired CustomerRepository customers;
    @Autowired BackendServerRepository servers;
    @Autowired ServerMetricLogRepository metricLogs;
    @Autowired AdminAccountSeeder seeder;
    @Autowired PasswordEncoder passwordEncoder;

    @Test
    void defaultAdminIsSeededOnceAndLogsInWithAdminRole() throws Exception {
        assertThat(customers.findByEmailIgnoreCase(ADMIN_EMAIL)).get()
                .satisfies(c -> assertThat(c.getRole()).isEqualTo(Role.ADMIN));
        assertThat(seeder.seed()).isFalse(); // already there: idempotent

        String token = login(ADMIN_EMAIL, ADMIN_PASSWORD);
        call(token, get("/api/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(ADMIN_EMAIL))
                .andExpect(jsonPath("$.role").value("ADMIN"));
    }

    @Test
    void adminSeesEveryTenantsWebsitesServersAndTotals() throws Exception {
        String admin = login(ADMIN_EMAIL, ADMIN_PASSWORD);
        JsonNode before = body(call(admin, get("/api/admin/overview")).andExpect(status().isOk()));

        Tenant alice = registerTenant("Alice College");
        String aliceSite = createWebsite(alice.token, uniqueHost("alice"));
        String a1 = addServer(alice.token, aliceSite, "Server-1", "http://127.0.0.1:9001");
        addServer(alice.token, aliceSite, "Server-2", "http://127.0.0.1:9002");

        Tenant bob = registerTenant("Bob Shop");
        String bobSite = createWebsite(bob.token, uniqueHost("bob"));
        String b1 = addServer(bob.token, bobSite, "Server-1", "http://127.0.0.1:9101");

        BackendServer bobServer = servers.findById(UUID.fromString(b1)).orElseThrow();
        bobServer.setStatus(ServerStatus.CIRCUIT_OPEN);
        bobServer.setConsecutiveFailures(3);
        servers.saveAndFlush(bobServer);
        logMetric(a1, 42.5, 120.0);

        // Overview: deltas, since the other tests in this class share the database.
        JsonNode after = body(call(admin, get("/api/admin/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.traffic.totalRequests").isNumber())
                .andExpect(jsonPath("$.generatedAt").isString()));
        assertThat(after.get("totalCustomers").asLong() - before.get("totalCustomers").asLong()).isEqualTo(2);
        assertThat(after.get("totalAdmins").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(after.get("totalWebsites").asLong() - before.get("totalWebsites").asLong()).isEqualTo(2);
        assertThat(delta(before, after, "total")).isEqualTo(3);
        assertThat(delta(before, after, "healthy")).isEqualTo(2);
        assertThat(delta(before, after, "circuitOpen")).isEqualTo(1);
        assertThat(delta(before, after, "unhealthy")).isEqualTo(1);

        // Websites: both tenants' sites, with owner, pool, live status and latest metrics.
        JsonNode sites = body(call(admin, get("/api/admin/websites")).andExpect(status().isOk()));
        JsonNode aliceView = find(sites, aliceSite);
        assertThat(aliceView.get("customerId").asText()).isEqualTo(alice.id);
        assertThat(aliceView.get("customerName").asText()).isEqualTo("Alice College");
        assertThat(aliceView.get("customerEmail").asText()).isEqualTo(alice.email);
        assertThat(aliceView.get("routingStrategy").asText()).isEqualTo("AI_WEIGHTED");
        assertThat(aliceView.get("isActive").asBoolean()).isTrue();
        assertThat(aliceView.get("servers")).hasSize(2);
        JsonNode aliceS1 = aliceView.get("servers").get(0);
        assertThat(aliceS1.get("serverName").asText()).isEqualTo("Server-1");
        assertThat(aliceS1.get("baseUrl").asText()).isEqualTo("http://127.0.0.1:9001");
        assertThat(aliceS1.get("status").asText()).isEqualTo("HEALTHY");
        assertThat(aliceS1.get("aiScore").asDouble()).isEqualTo(50.0);
        assertThat(aliceS1.get("metricsSource").asText()).isEqualTo("RAW");
        assertThat(aliceS1.get("metrics").get("cpuUsage").asDouble()).isEqualTo(42.5);
        assertThat(aliceS1.get("metrics").get("responseTimeMs").asDouble()).isEqualTo(120.0);
        assertThat(aliceView.get("servers").get(1).get("metrics").isNull()).isTrue(); // never sampled

        JsonNode bobView = find(sites, bobSite);
        assertThat(bobView.get("customerEmail").asText()).isEqualTo(bob.email);
        assertThat(bobView.get("healthyServerCount").asLong()).isZero();
        assertThat(bobView.get("servers").get(0).get("status").asText()).isEqualTo("CIRCUIT_OPEN");
        assertThat(bobView.get("servers").get(0).get("consecutiveFailures").asInt()).isEqualTo(3);

        // Customers: per-tenant counts.
        JsonNode list = body(call(admin, get("/api/admin/customers")).andExpect(status().isOk()));
        JsonNode aliceRow = find(list, alice.id);
        assertThat(aliceRow.get("role").asText()).isEqualTo("CUSTOMER");
        assertThat(aliceRow.get("websiteCount").asLong()).isEqualTo(1);
        assertThat(aliceRow.get("serverCount").asLong()).isEqualTo(2);
        assertThat(aliceRow.get("healthyServerCount").asLong()).isEqualTo(2);
        assertThat(aliceRow.has("passwordHash")).isFalse();
        assertThat(find(list, bob.id).get("healthyServerCount").asLong()).isZero();
        JsonNode adminRow = findBy(list, "email", ADMIN_EMAIL);
        assertThat(adminRow.get("role").asText()).isEqualTo("ADMIN");
    }

    @Test
    void customerTokenGets403OnEveryAdminEndpointAndAnonymousGets401() throws Exception {
        Tenant carol = registerTenant("Carol");
        for (String path : List.of("/api/admin/overview", "/api/admin/websites", "/api/admin/customers")) {
            call(carol.token, get(path))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.status").value(403));
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void customerEndpointsStayTenantScopedAlongsideAdmin() throws Exception {
        Tenant dave = registerTenant("Dave");
        String daveSite = createWebsite(dave.token, uniqueHost("dave"));
        Tenant erin = registerTenant("Erin");

        call(erin.token, get("/api/websites")).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        call(erin.token, get("/api/websites/{id}", daveSite)).andExpect(status().isNotFound());

        // The admin's own /api/websites is still its own tenant view, not the platform view.
        String admin = login(ADMIN_EMAIL, ADMIN_PASSWORD);
        JsonNode adminOwn = body(call(admin, get("/api/websites")).andExpect(status().isOk()));
        adminOwn.forEach(w -> assertThat(w.get("id").asText()).isNotEqualTo(daveSite));
    }

    @Test
    void seederNeverPromotesAnExistingCustomerAndRejectsShortPasswords() throws Exception {
        Tenant frank = registerTenant("Frank");
        AdminAccountSeeder takeover = new AdminAccountSeeder(
                new AdminProperties(true, frank.email, "another-password", null), customers, passwordEncoder);
        assertThat(takeover.seed()).isFalse();
        assertThat(customers.findByEmailIgnoreCase(frank.email).orElseThrow().getRole()).isEqualTo(Role.CUSTOMER);

        AdminAccountSeeder weak = new AdminAccountSeeder(
                new AdminProperties(true, "weak@smartlb.local", "short", null), customers, passwordEncoder);
        assertThatThrownBy(weak::seed).isInstanceOf(IllegalStateException.class).hasMessageContaining("at least 8");

        AdminAccountSeeder off = new AdminAccountSeeder(
                new AdminProperties(true, "", "", null), customers, passwordEncoder);
        assertThat(off.seed()).isFalse();
        assertThat(customers.findByEmailIgnoreCase("weak@smartlb.local")).isEmpty();
    }

    // ------------------------------------------------------------------ helpers

    private record Tenant(String id, String email, String token) {
    }

    private Tenant registerTenant(String name) throws Exception {
        String email = "tenant-" + UUID.randomUUID() + "@example.com";
        JsonNode res = body(mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"email\":\"" + email + "\",\"password\":\"password123\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.customer.role").value("CUSTOMER")));
        return new Tenant(res.get("customer").get("id").asText(), email, res.get("accessToken").asText());
    }

    private String login(String email, String password) throws Exception {
        return body(mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customer.role").value("ADMIN"))).get("accessToken").asText();
    }

    private String createWebsite(String token, String host) throws Exception {
        MockHttpServletRequestBuilder req = post("/api/websites").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Site\",\"domainHost\":\"" + host + "\"}");
        return body(call(token, req).andExpect(status().isCreated())).get("id").asText();
    }

    private String addServer(String token, String siteId, String name, String url) throws Exception {
        MockHttpServletRequestBuilder req = post("/api/websites/{id}/servers", siteId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"serverName\":\"" + name + "\",\"baseUrl\":\"" + url + "\"}");
        return body(call(token, req).andExpect(status().isCreated())).get("id").asText();
    }

    private void logMetric(String serverId, double cpu, double responseMs) {
        ServerMetricLog log = new ServerMetricLog();
        log.setBackendServer(servers.getReferenceById(UUID.fromString(serverId)));
        log.setCpuUsage(cpu);
        log.setResponseTimeMs(responseMs);
        metricLogs.saveAndFlush(log);
    }

    private ResultActions call(String token, MockHttpServletRequestBuilder req) throws Exception {
        return mvc.perform(req.header("Authorization", "Bearer " + token));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static long delta(JsonNode before, JsonNode after, String serverField) {
        return after.get("servers").get(serverField).asLong() - before.get("servers").get(serverField).asLong();
    }

    private static JsonNode find(JsonNode array, String id) {
        return findBy(array, "id", id);
    }

    private static JsonNode findBy(JsonNode array, String field, String value) {
        List<String> seen = new ArrayList<>();
        for (JsonNode n : array) {
            if (value.equals(n.get(field).asText())) {
                return n;
            }
            seen.add(n.get(field).asText());
        }
        throw new AssertionError("no element with " + field + "=" + value + " in " + seen);
    }

    private static String uniqueHost(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + ".local";
    }
}
