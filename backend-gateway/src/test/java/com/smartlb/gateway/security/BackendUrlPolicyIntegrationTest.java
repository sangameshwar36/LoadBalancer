package com.smartlb.gateway.security;

import com.fasterxml.jackson.databind.ObjectMapper;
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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The server API with the production setting {@code allow-private-backends=false}. */
@SpringBootTest(properties = {
        "smartlb.security.allow-private-backends=false",
        "spring.datasource.url=jdbc:h2:mem:ssrf-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BackendUrlPolicyIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void privateAndMetadataBackendsAreRejectedWith400InStrictMode() throws Exception {
        String token = register();
        String site = json.readTree(call(token, post("/api/websites"),
                        "{\"name\":\"s\",\"domainHost\":\"ssrf-" + UUID.randomUUID().toString().substring(0, 8)
                                + ".example\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();

        for (String url : new String[]{"http://127.0.0.1:9001", "http://[::1]:9002", "http://10.0.0.5",
                "http://172.20.1.1", "http://192.168.0.10", "http://169.254.169.254", "http://localhost:9003"}) {
            call(token, post("/api/websites/{id}/servers", site),
                    "{\"serverName\":\"x\",\"baseUrl\":\"" + url + "\"}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fieldErrors.baseUrl").exists());
        }

        String id = json.readTree(call(token, post("/api/websites/{id}/servers", site),
                        "{\"serverName\":\"pub\",\"baseUrl\":\"http://93.184.216.34:8080\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();
        call(token, put("/api/websites/{w}/servers/{s}", site, id), "{\"baseUrl\":\"http://192.168.1.1\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.baseUrl").exists());
    }

    private String register() throws Exception {
        String email = "ssrf-" + UUID.randomUUID() + "@example.com";
        return json.readTree(mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"T\",\"email\":\"" + email + "\",\"password\":\"password123\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
                .get("accessToken").asText();
    }

    private ResultActions call(String token, MockHttpServletRequestBuilder req, String body) throws Exception {
        return mvc.perform(req.header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
