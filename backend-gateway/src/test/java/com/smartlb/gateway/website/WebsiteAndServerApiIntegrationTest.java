package com.smartlb.gateway.website;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.ServerMetricLog;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.ServerMetricLogRepository;
import com.smartlb.gateway.repository.WebsiteRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.UUID;

import static org.hamcrest.Matchers.nullValue;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WebsiteAndServerApiIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired WebsiteRepository websites;
    @Autowired BackendServerRepository servers;
    @Autowired ServerMetricLogRepository metricLogs;

    // ------------------------------------------------------------------ happy path

    @Test
    void createWebsiteAndAttachThreeServers() throws Exception {
        String token = registerCustomer();
        String host = uniqueHost("sample-clg");

        // Mixed case, scheme, port and path are stripped from domainHost.
        JsonNode site = body(call(token, post("/api/websites"),
                "{\"name\":\"sample_clg\",\"domainHost\":\"HTTP://" + host.toUpperCase() + ":8080/home\","
                        + "\"routingStrategy\":\"AI_WEIGHTED\"}")
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(jsonPath("$.name").value("sample_clg"))
                .andExpect(jsonPath("$.domainHost").value(host))
                .andExpect(jsonPath("$.routingStrategy").value("AI_WEIGHTED"))
                .andExpect(jsonPath("$.isActive").value(true))
                .andExpect(jsonPath("$.serverCount").value(0)));
        String siteId = site.get("id").asText();

        for (int port = 9001; port <= 9003; port++) {
            call(token, post("/api/websites/{id}/servers", siteId),
                    "{\"serverName\":\"Server-" + (port - 9000) + "\",\"baseUrl\":\"http://127.0.0.1:" + port + "/\","
                            + "\"healthEndpoint\":\"/health\",\"metricsEndpoint\":\"/metrics\"}")
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.baseUrl").value("http://127.0.0.1:" + port)) // trailing slash stripped
                    .andExpect(jsonPath("$.websiteId").value(siteId))
                    .andExpect(jsonPath("$.status").value("HEALTHY"))
                    .andExpect(jsonPath("$.aiScore").value(50.0))
                    .andExpect(jsonPath("$.consecutiveFailures").value(0))
                    .andExpect(jsonPath("$.lastCheckedAt").hasJsonPath())
                    .andExpect(jsonPath("$.lastCheckedAt").value(nullValue()));
        }

        call(token, get("/api/websites/{id}/servers", siteId), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].serverName").value("Server-1"))
                .andExpect(jsonPath("$[2].baseUrl").value("http://127.0.0.1:9003"));

        call(token, get("/api/websites/{id}", siteId), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.servers.length()").value(3))
                .andExpect(jsonPath("$.serverCount").value(3))
                .andExpect(jsonPath("$.healthyServerCount").value(3));

        // Mark one server DOWN (as the poller will) and check the list summary counts.
        BackendServer s3 = servers.findAllByWebsiteIdOrderByServerNameAsc(UUID.fromString(siteId)).get(2);
        s3.setStatus(ServerStatus.DOWN);
        servers.saveAndFlush(s3);

        call(token, get("/api/websites"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(siteId))
                .andExpect(jsonPath("$[0].serverCount").value(3))
                .andExpect(jsonPath("$[0].healthyServerCount").value(2))
                .andExpect(jsonPath("$[0].servers").doesNotExist());
    }

    @Test
    void updateAndDeleteWebsiteAndServers() throws Exception {
        String token = registerCustomer();
        String siteId = createWebsite(token, uniqueHost("site"));
        String serverId = addServer(token, siteId, "Server-1", "http://127.0.0.1:9001");
        addServer(token, siteId, "Server-2", "http://127.0.0.1:9002");

        // Partial website update.
        String newHost = uniqueHost("renamed");
        call(token, put("/api/websites/{id}", siteId),
                "{\"domainHost\":\"" + newHost + ":443\",\"routingStrategy\":\"ROUND_ROBIN\",\"isActive\":false}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("My Site"))
                .andExpect(jsonPath("$.domainHost").value(newHost))
                .andExpect(jsonPath("$.routingStrategy").value("ROUND_ROBIN"))
                .andExpect(jsonPath("$.isActive").value(false))
                .andExpect(jsonPath("$.serverCount").value(2));

        // Changing a server's baseUrl resets its runtime state.
        BackendServer s1 = servers.findById(UUID.fromString(serverId)).orElseThrow();
        s1.setStatus(ServerStatus.CIRCUIT_OPEN);
        s1.setAiScore(5.0);
        s1.setConsecutiveFailures(7);
        servers.saveAndFlush(s1);

        call(token, put("/api/websites/{w}/servers/{s}", siteId, serverId),
                "{\"serverName\":\"Primary\",\"baseUrl\":\"https://Backend.Example.com:8443/api/\","
                        + "\"healthEndpoint\":\"/healthz\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serverName").value("Primary"))
                .andExpect(jsonPath("$.baseUrl").value("https://backend.example.com:8443/api"))
                .andExpect(jsonPath("$.healthEndpoint").value("/healthz"))
                .andExpect(jsonPath("$.metricsEndpoint").value("/metrics"))
                .andExpect(jsonPath("$.status").value("HEALTHY"))
                .andExpect(jsonPath("$.aiScore").value(50.0))
                .andExpect(jsonPath("$.consecutiveFailures").value(0));

        // Delete one server (with metric history).
        logMetric(serverId);
        call(token, delete("/api/websites/{w}/servers/{s}", siteId, serverId), null)
                .andExpect(status().isNoContent());
        assertThat(metricLogs.countByBackendServerId(UUID.fromString(serverId))).isZero();
        call(token, get("/api/websites/{w}/servers/{s}", siteId, serverId), null)
                .andExpect(status().isNotFound());

        // Delete the website: the remaining server and its metric logs go with it.
        String remaining = servers.findAllByWebsiteIdOrderByServerNameAsc(UUID.fromString(siteId)).get(0).getId().toString();
        logMetric(remaining);
        call(token, delete("/api/websites/{id}", siteId), null).andExpect(status().isNoContent());

        assertThat(websites.existsById(UUID.fromString(siteId))).isFalse();
        assertThat(servers.countByWebsiteId(UUID.fromString(siteId))).isZero();
        assertThat(metricLogs.countByBackendServerId(UUID.fromString(remaining))).isZero();
        call(token, get("/api/websites/{id}", siteId), null).andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ tenant isolation

    @Test
    void customerBCannotSeeOrTouchCustomerAData() throws Exception {
        String tokenA = registerCustomer();
        String tokenB = registerCustomer();
        String hostA = uniqueHost("tenant-a");
        String siteA = createWebsite(tokenA, hostA);
        String serverA = addServer(tokenA, siteA, "Server-1", "http://127.0.0.1:9001");
        String siteB = createWebsite(tokenB, uniqueHost("tenant-b"));

        // B's list contains only B's site.
        call(tokenB, get("/api/websites"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(siteB));

        // Every website operation on A's id is a 404 for B (same response as a random id).
        expectNotFound(call(tokenB, get("/api/websites/{id}", siteA), null));
        expectNotFound(call(tokenB, put("/api/websites/{id}", siteA), "{\"name\":\"hijacked\"}"));
        expectNotFound(call(tokenB, delete("/api/websites/{id}", siteA), null));
        expectNotFound(call(tokenB, get("/api/websites/{id}", UUID.randomUUID()), null));

        // Every server operation under A's website is a 404 for B.
        expectNotFound(call(tokenB, get("/api/websites/{id}/servers", siteA), null));
        expectNotFound(call(tokenB, post("/api/websites/{id}/servers", siteA),
                "{\"serverName\":\"evil\",\"baseUrl\":\"http://10.0.0.66\"}"));
        expectNotFound(call(tokenB, get("/api/websites/{w}/servers/{s}", siteA, serverA), null));
        expectNotFound(call(tokenB, put("/api/websites/{w}/servers/{s}", siteA, serverA),
                "{\"baseUrl\":\"http://10.0.0.66\"}"));
        expectNotFound(call(tokenB, delete("/api/websites/{w}/servers/{s}", siteA, serverA), null));

        // B cannot reach A's server by putting it under B's own website id either.
        expectNotFound(call(tokenB, get("/api/websites/{w}/servers/{s}", siteB, serverA), null));
        expectNotFound(call(tokenB, put("/api/websites/{w}/servers/{s}", siteB, serverA), "{\"serverName\":\"x\"}"));
        expectNotFound(call(tokenB, delete("/api/websites/{w}/servers/{s}", siteB, serverA), null));
        // ...and A cannot address its own server through B's website id.
        expectNotFound(call(tokenA, get("/api/websites/{w}/servers/{s}", siteB, serverA), null));

        // A's data is untouched.
        call(tokenA, get("/api/websites/{id}", siteA), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("My Site"))
                .andExpect(jsonPath("$.domainHost").value(hostA))
                .andExpect(jsonPath("$.servers.length()").value(1))
                .andExpect(jsonPath("$.servers[0].serverName").value("Server-1"))
                .andExpect(jsonPath("$.servers[0].baseUrl").value("http://127.0.0.1:9001"));
    }

    @Test
    void unauthenticatedRequestsAreRejected() throws Exception {
        mvc.perform(get("/api/websites")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/websites").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\",\"domainHost\":\"x.local\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/websites/{id}/servers", UUID.randomUUID())).andExpect(status().isUnauthorized());
    }

    // ------------------------------------------------------------------ duplicates (409)

    @Test
    void duplicateDomainHostIsConflictAcrossTenants() throws Exception {
        String tokenA = registerCustomer();
        String tokenB = registerCustomer();
        String host = uniqueHost("taken");
        createWebsite(tokenA, host);

        // Same host in different spelling, by another customer.
        call(tokenB, post("/api/websites"),
                "{\"name\":\"copycat\",\"domainHost\":\"https://" + host.toUpperCase() + ":8443/\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(jsonPath("$.fieldErrors.domainHost").exists());

        // Renaming an existing site onto a taken host is also a conflict...
        String other = createWebsite(tokenB, uniqueHost("other"));
        call(tokenB, put("/api/websites/{id}", other), "{\"domainHost\":\"" + host + "\"}")
                .andExpect(status().isConflict());
        // ...but "updating" a site to its own host is fine.
        String own = createWebsite(tokenA, uniqueHost("own"));
        String ownHost = body(call(tokenA, get("/api/websites/{id}", own), null)).get("domainHost").asText();
        call(tokenA, put("/api/websites/{id}", own), "{\"domainHost\":\"" + ownHost + "\"}")
                .andExpect(status().isOk());
    }

    @Test
    void duplicateBaseUrlIsConflictWithinOneWebsiteOnly() throws Exception {
        String token = registerCustomer();
        String site1 = createWebsite(token, uniqueHost("pool-1"));
        String site2 = createWebsite(token, uniqueHost("pool-2"));
        addServer(token, site1, "Server-1", "http://127.0.0.1:9001");
        String s2 = addServer(token, site1, "Server-2", "http://127.0.0.1:9002");

        // Same URL after normalization (case, trailing slash).
        call(token, post("/api/websites/{id}/servers", site1),
                "{\"serverName\":\"Dup\",\"baseUrl\":\"HTTP://127.0.0.1:9001///\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.fieldErrors.baseUrl").exists());

        // Updating another server onto an existing URL is a conflict.
        call(token, put("/api/websites/{w}/servers/{s}", site1, s2), "{\"baseUrl\":\"http://127.0.0.1:9001\"}")
                .andExpect(status().isConflict());

        // The same URL in a different website's pool is allowed.
        call(token, post("/api/websites/{id}/servers", site2),
                "{\"serverName\":\"Shared\",\"baseUrl\":\"http://127.0.0.1:9001\"}")
                .andExpect(status().isCreated());
    }

    // ------------------------------------------------------------------ validation (400)

    @Test
    void invalidInputIsRejected() throws Exception {
        String token = registerCustomer();

        call(token, post("/api/websites"), "{\"name\":\"x\",\"domainHost\":\"bad host!\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.domainHost").exists());
        call(token, post("/api/websites"), "{\"name\":\"\",\"domainHost\":\"\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.name").exists())
                .andExpect(jsonPath("$.fieldErrors.domainHost").exists());
        call(token, post("/api/websites"), "{\"name\":\"x\",\"domainHost\":\"x.local\",\"routingStrategy\":\"RANDOM\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.routingStrategy").exists());

        String site = createWebsite(token, uniqueHost("validation"));
        for (String badUrl : new String[]{"ftp://127.0.0.1:9001", "127.0.0.1:9001", "not a url",
                "http://", "http://user:pw@127.0.0.1", "http://127.0.0.1:9001?x=1", "http://127.0.0.1:99999"}) {
            call(token, post("/api/websites/{id}/servers", site),
                    "{\"serverName\":\"S\",\"baseUrl\":\"" + badUrl + "\"}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fieldErrors.baseUrl").exists());
        }
        call(token, post("/api/websites/{id}/servers", site),
                "{\"serverName\":\"S\",\"baseUrl\":\"http://127.0.0.1:9001\",\"healthEndpoint\":\"health\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.healthEndpoint").exists());
        call(token, put("/api/websites/{id}", site), "{\"name\":\"   \"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.name").exists());
        call(token, get("/api/websites/not-a-uuid"), null).andExpect(status().isBadRequest());
    }

    @Test
    void defaultsApplyWhenOptionalFieldsOmitted() throws Exception {
        String token = registerCustomer();
        String site = body(call(token, post("/api/websites"),
                "{\"name\":\"defaults\",\"domainHost\":\"" + uniqueHost("defaults") + "\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.routingStrategy").value("AI_WEIGHTED"))).get("id").asText();
        call(token, post("/api/websites/{id}/servers", site),
                "{\"serverName\":\"S\",\"baseUrl\":\"http://127.0.0.1:80\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.baseUrl").value("http://127.0.0.1"))
                .andExpect(jsonPath("$.healthEndpoint").value("/health"))
                .andExpect(jsonPath("$.metricsEndpoint").value("/metrics"));
    }

    // ------------------------------------------------------------------ helpers

    private String registerCustomer() throws Exception {
        String email = "user-" + UUID.randomUUID() + "@example.com";
        JsonNode res = body(mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Tester\",\"email\":\"" + email + "\",\"password\":\"password123\"}"))
                .andExpect(status().isCreated()));
        return res.get("accessToken").asText();
    }

    private String createWebsite(String token, String host) throws Exception {
        return body(call(token, post("/api/websites"), "{\"name\":\"My Site\",\"domainHost\":\"" + host + "\"}")
                .andExpect(status().isCreated())).get("id").asText();
    }

    private String addServer(String token, String siteId, String name, String url) throws Exception {
        return body(call(token, post("/api/websites/{id}/servers", siteId),
                "{\"serverName\":\"" + name + "\",\"baseUrl\":\"" + url + "\"}")
                .andExpect(status().isCreated())).get("id").asText();
    }

    private void logMetric(String serverId) {
        ServerMetricLog log = new ServerMetricLog();
        log.setBackendServer(servers.getReferenceById(UUID.fromString(serverId)));
        log.setCpuUsage(10.0);
        metricLogs.saveAndFlush(log);
        assertThat(metricLogs.countByBackendServerId(UUID.fromString(serverId))).isEqualTo(1);
    }

    private ResultActions call(String token, MockHttpServletRequestBuilder req, String content) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (content != null) {
            req.contentType(MediaType.APPLICATION_JSON).content(content);
        }
        return mvc.perform(req);
    }

    private static void expectNotFound(ResultActions result) throws Exception {
        result.andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static String uniqueHost(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + ".local";
    }
}
