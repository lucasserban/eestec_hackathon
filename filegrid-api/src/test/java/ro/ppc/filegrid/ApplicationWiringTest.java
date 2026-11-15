package ro.ppc.filegrid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Boots the whole application context (all beans, configuration binding,
 * security chain, request mappings, metrics) WITHOUT any database or storage —
 * proving the wiring is sound and FileGrid starts even when backends are down.
 * Only behaviour that does not need PostgreSQL is asserted here.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=false",
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/unreachable",
        "spring.datasource.hikari.initialization-fail-timeout=-1",
        "spring.datasource.hikari.connection-timeout=250",
        "management.health.db.enabled=false",
        "filegrid.storage.db.url=jdbc:postgresql://127.0.0.1:1/unreachable",
        "filegrid.storage.s3.endpoint=http://127.0.0.1:1",
        "filegrid.storage.ftp.host=127.0.0.1",
        "filegrid.storage.ftp.port=1",
        "filegrid.security.admin-password=correct-horse",
        "filegrid.security.api-key=fg_test_key",
        "filegrid.security.jwt-secret=dGVzdC1zZWNyZXQtdGhhdC1pcy1hdC1sZWFzdC0zMi1ieXRlcy1sb25nIQ==",
        "filegrid.crypto.master-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "filegrid.upload.staging-dir=target/test-staging",
        "filegrid.simulator.url=http://127.0.0.1:1",
})
@AutoConfigureMockMvc
@AutoConfigureObservability // tests disable metrics export by default
class ApplicationWiringTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper mapper;

    @Test
    void publicHealthIsOpenAndTraced() throws Exception {
        mvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(header().exists("X-Trace-Id"));
    }

    @Test
    void incomingTraceIdIsPropagated() throws Exception {
        mvc.perform(get("/api/v1/health").header("X-Trace-Id", "demo-trace-0001"))
                .andExpect(header().string("X-Trace-Id", "demo-trace-0001"));
    }

    @Test
    void apiRequiresAuthentication() throws Exception {
        mvc.perform(get("/api/v1/files"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void loginIssuesJwtAndRejectsBadPasswords() throws Exception {
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"nope\"}"))
                .andExpect(status().isUnauthorized());
        String token = login();
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("admin"));
    }

    @Test
    void tamperedJwtIsRejected() throws Exception {
        String token = login();
        String[] parts = token.split("\\.");
        String forgedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"admin\",\"roles\":[\"ADMIN\"],\"exp\":4102444800}".getBytes());
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + parts[0] + "." + forgedPayload + "." + parts[2]))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void meterEndpointNeedsValidApiKeyAndValidatesPayload() throws Exception {
        mvc.perform(post("/api/v1/meter-readings").header("X-API-Key", "wrong").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_API_KEY"));
        mvc.perform(post("/api/v1/meter-readings").header("X-API-Key", "fg_test_key").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"meterId\":\"RO-MUN-000001\",\"region\":\"Atlantis\",\"timestamp\":\"2026-11-14T10:00:00Z\",\"kwh\":1,\"voltage\":230}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REGION"));
        mvc.perform(post("/api/v1/meter-readings").header("X-API-Key", "fg_test_key").contentType(MediaType.APPLICATION_JSON)
                        .content("not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_JSON"));
    }

    @Test
    void deviceKeyCannotUploadPersonalDataOrUseAdminApis() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "id-card.pdf", "application/pdf", new byte[]{1, 2, 3});
        mvc.perform(multipart("/api/v1/files").file(file).param("category", "CONNECTION_DOCS").header("X-API-Key", "fg_test_key"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/policies").header("X-API-Key", "fg_test_key"))
                .andExpect(status().isForbidden());
    }

    @Test
    void faultRecordsRequireRegionAndSeverity() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "trip.dat", "application/octet-stream", new byte[]{1, 2, 3});
        mvc.perform(multipart("/api/v1/files").file(file).param("category", "FAULT_RECORDS").header("X-API-Key", "fg_test_key"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("REGION_REQUIRED"));
    }

    @Test
    void downloadTicketQueryParamOnlyWorksOnContentEndpoint() throws Exception {
        String token = login();
        mvc.perform(get("/api/v1/policies").param("access_token", token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void asyncBulkheadPathStaysAuthenticated() throws Exception {
        // Valid reading → handed to meter-executor → async dispatch. With no database the
        // ingest fails, but it must fail as a server error, never as 401/403 on re-dispatch.
        MvcResult started = mvc.perform(post("/api/v1/meter-readings").header("X-API-Key", "fg_test_key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"meterId\":\"RO-BAN-000042\",\"region\":\"Banat\",\"timestamp\":\"2026-11-14T10:00:00Z\",\"kwh\":0.5,\"voltage\":231.2}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        started.getAsyncResult(10_000);
        int status = mvc.perform(asyncDispatch(started)).andReturn().getResponse().getStatus();
        assertThat(status).isGreaterThanOrEqualTo(500);
    }

    @Test
    void prometheusEndpointExposesFileGridMetrics() throws Exception {
        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("filegrid_storage_up")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("filegrid_bulkhead_active")));
    }

    @Autowired
    ro.ppc.filegrid.security.TokenService tokenService;

    @Test
    void regularUserCannotReachAdminApis() throws Exception {
        String user = "Bearer " + tokenService.issueSession("bob", java.util.List.of("FIELD")).token();
        for (String path : new String[]{"/api/v1/policies", "/api/v1/users", "/api/v1/chaos/storage",
                "/api/v1/simulator/status", "/api/v1/audit", "/api/v1/analytics/summary", "/api/v1/alerts", "/api/v1/metrics/summary"}) {
            mvc.perform(get(path).header("Authorization", user)).andExpect(status().isForbidden());
        }
        mvc.perform(post("/api/v1/users").header("Authorization", user).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"eve\",\"password\":\"password123\",\"role\":\"ADMIN\"}"))
                .andExpect(status().isForbidden());
        // FIELD user cannot upload CONNECTION_DOCS (only FAULT_RECORDS and DRONE_VIDEOS)
        MockMultipartFile doc = new MockMultipartFile("file", "id.pdf", "application/pdf", new byte[]{1, 2, 3});
        mvc.perform(multipart("/api/v1/files").file(doc).param("category", "CONNECTION_DOCS").header("Authorization", user))
                .andExpect(status().isForbidden());
    }

    @Test
    void dispatchUserCanReachObservabilityAndAlertsButNotAdminApis() throws Exception {
        String dispatch = "Bearer " + tokenService.issueSession("disp1", java.util.List.of("DISPATCH")).token();
        for (String path : new String[]{"/api/v1/files", "/api/v1/metrics/summary", "/api/v1/analytics/summary", "/api/v1/alerts"}) {
            int s = mvc.perform(get(path).header("Authorization", dispatch)).andReturn().getResponse().getStatus();
            assertThat(s).isNotIn(401, 403);
        }
        // Dispatch can fetch assignable users & groups for ticket resolution
        mvc.perform(get("/api/v1/alerts/assignees").header("Authorization", dispatch))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.users").isArray())
                .andExpect(jsonPath("$.groups").isArray());
        // Dispatch can trigger manual alerts
        int postAlert = mvc.perform(post("/api/v1/alerts").header("Authorization", dispatch)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Linie 110kV indisponibila\",\"message\":\"Echipa trimisa in Dobrogea\",\"severity\":\"CRITICAL\",\"region\":\"Dobrogea\"}"))
                .andReturn().getResponse().getStatus();
        assertThat(postAlert).isNotIn(401, 403);
        // Dispatch cannot reach policies, chaos or users
        for (String path : new String[]{"/api/v1/policies", "/api/v1/users", "/api/v1/chaos/storage"}) {
            mvc.perform(get(path).header("Authorization", dispatch)).andExpect(status().isForbidden());
        }
    }

    @Test
    void fieldUserCanReadOwnAssignedTicketsButNotTheDispatchQueue() throws Exception {
        String field = "Bearer " + tokenService.issueSession("teren_dobrogea_1", java.util.List.of("FIELD")).token();
        // No database here, so the handler may fail (5xx) — but never 401/403.
        int s = mvc.perform(get("/api/v1/alerts/mine").header("Authorization", field)).andReturn().getResponse().getStatus();
        assertThat(s).isNotIn(401, 403);
        mvc.perform(get("/api/v1/alerts").header("Authorization", field)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/alerts/1/assign").header("Authorization", field)).andExpect(status().isForbidden());
    }

    @Test
    void regularUserPassesSecurityOnFileEndpoints() throws Exception {
        String user = "Bearer " + tokenService.issueSession("bob", java.util.List.of("USER")).token();
        // No database here, so the handler may fail (5xx) — but never 401/403.
        int s = mvc.perform(get("/api/v1/files").header("Authorization", user)).andReturn().getResponse().getStatus();
        assertThat(s).isNotIn(401, 403);
        mvc.perform(get("/api/v1/auth/me").header("Authorization", user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("bob"));
    }

    @Test
    void adminTokenCanReachUserAdministration() throws Exception {
        int s = mvc.perform(get("/api/v1/users").header("Authorization", "Bearer " + login()))
                .andReturn().getResponse().getStatus();
        assertThat(s).isNotIn(401, 403);
    }

    private String login() throws Exception {
        MvcResult r = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"correct-horse\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = mapper.readTree(r.getResponse().getContentAsString());
        assertThat(body.path("roles").get(0).asText()).isEqualTo("ADMIN");
        return body.path("token").asText();
    }
}
