package com.smartlb.gateway.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartlb.gateway.domain.BackendServer;
import com.smartlb.gateway.domain.Customer;
import com.smartlb.gateway.domain.RoutingStrategy;
import com.smartlb.gateway.domain.ServerStatus;
import com.smartlb.gateway.domain.Website;
import com.smartlb.gateway.repository.BackendServerRepository;
import com.smartlb.gateway.repository.CustomerRepository;
import com.smartlb.gateway.repository.WebsiteRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthControllerIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired CustomerRepository customers;
    @Autowired WebsiteRepository websites;
    @Autowired BackendServerRepository servers;
    @Autowired TransactionTemplate tx;

    @Test
    void registerLoginAndMe() throws Exception {
        String body = """
                {"name":"Alice","email":"Alice@Example.com","password":"s3cretPass!"}""";
        String registered = mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.customer.email").value("alice@example.com"))
                .andExpect(jsonPath("$.customer.role").value("CUSTOMER"))
                .andExpect(jsonPath("$.customer.passwordHash").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(registered).get("accessToken").asText()).isNotBlank();

        // duplicate email (case-insensitive) -> 409
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("Alice@Example.com", "alice@example.COM")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(jsonPath("$.timestamp").exists());

        String login = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"alice@example.com\",\"password\":\"s3cretPass!\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String token = json.readTree(login).get("accessToken").asText();

        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Alice"))
                .andExpect(jsonPath("$.email").value("alice@example.com"));
    }

    @Test
    void wrongPasswordIs401() throws Exception {
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Bob\",\"email\":\"bob@example.com\",\"password\":\"correct-horse\"}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bob@example.com\",\"password\":\"wrong-password\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid email or password"));
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nobody@example.com\",\"password\":\"whatever1\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void protectedEndpointsRequireValidToken() throws Exception {
        mvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.error").value("Unauthorized"));
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer not.a.jwt"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/websites"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());
    }

    @Test
    void validationErrorsAreReported() throws Exception {
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\",\"email\":\"not-an-email\",\"password\":\"short\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.fieldErrors.name").exists())
                .andExpect(jsonPath("$.fieldErrors.email").exists())
                .andExpect(jsonPath("$.fieldErrors.password").exists());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("{oops"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Malformed JSON request body"));
    }

    @Test
    void entityGraphPersistsWithDefaultsAndCascades() {
        tx.executeWithoutResult(s -> {
            Customer c = customers.save(new Customer("Tenant", "tenant@example.com", "{bcrypt}x"));
            Website w = new Website("sample_clg", "sample-clg.local");
            c.addWebsite(w);
            w.addBackendServer(new BackendServer("Server-1", "http://127.0.0.1:9001"));
            w.addBackendServer(new BackendServer("Server-2", "http://127.0.0.1:9002"));
            websites.saveAndFlush(w);
        });

        Website w = websites.findByDomainHostIgnoreCaseAndIsActiveTrue("SAMPLE-CLG.local").orElseThrow();
        assertThat(w.getRoutingStrategy()).isEqualTo(RoutingStrategy.AI_WEIGHTED);
        assertThat(w.getCreatedAt()).isNotNull();
        assertThat(w.getBackendServers()).hasSize(2).allSatisfy(b -> {
            assertThat(b.getStatus()).isEqualTo(ServerStatus.HEALTHY);
            assertThat(b.getAiScore()).isEqualTo(50.0);
            assertThat(b.getHealthEndpoint()).isEqualTo("/health");
            assertThat(b.getMetricsEndpoint()).isEqualTo("/metrics");
            assertThat(b.getConsecutiveFailures()).isZero();
        });

        websites.deleteById(w.getId());
        assertThat(servers.count()).isZero();
    }
}
