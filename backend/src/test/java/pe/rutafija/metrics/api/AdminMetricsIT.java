package pe.rutafija.metrics.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import pe.rutafija.identity.application.JwtService;
import pe.rutafija.identity.application.OtpEmailSender;
import pe.rutafija.identity.domain.AppUser;
import pe.rutafija.identity.domain.UserRole;
import pe.rutafija.identity.infrastructure.AppUserRepository;
import pe.rutafija.organization.domain.Organization;
import pe.rutafija.organization.infrastructure.OrganizationRepository;
import pe.rutafija.shared.config.SecurityProperties;
import pe.rutafija.support.NativePostgresIntegrationTest;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminMetricsIT extends NativePostgresIntegrationTest {

    private static final String PATH = "/api/v1/admin/metrics";
    private static final List<String> READINGS = List.of("backend", "database", "uptimeSeconds", "heapUsedMiB",
            "heapMaxMiB", "nonHeapUsedMiB", "processCpuPercent", "liveThreads", "poolMaxConnections",
            "collectionLatencyMs");

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper json;
    @Autowired
    AppUserRepository users;
    @Autowired
    OrganizationRepository organizations;
    @Autowired
    JwtService jwt;
    @Autowired
    JwtEncoder encoder;
    @Autowired
    SecurityProperties security;
    @Autowired
    JdbcTemplate jdbc;
    @MockitoBean
    OtpEmailSender email;

    @Test
    void liveAdminReceivesOnlyTheDocumentedPlatformReadings() throws Exception {
        var admin = user(organization("North"), UserRole.ADMIN, "metrics-admin");
        String body = mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueAccessToken(admin))))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn().getResponse().getContentAsString();
        assertSnapshot(json.readTree(body));
        assertThat(body).doesNotContain(admin.getEmail(), admin.getOrganizationId().toString(),
                "jdbc:", "http.server.requests", "hikaricp", "HikariPool", "stackTrace");
    }

    @Test
    void leavesWriteAndActuatorRoutesUnavailableAndRejectsOtherRoles() throws Exception {
        var company = organization("South");
        var admin = user(company, UserRole.ADMIN, "metrics-admin");
        var driver = user(company, UserRole.CONDUCTOR, "metrics-driver");
        var superAdmin = user(null, UserRole.SUPER_ADMIN, "metrics-super");
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        for (AppUser excluded : List.of(driver, superAdmin)) {
            mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueAccessToken(excluded))))
                    .andExpect(status().isForbidden());
        }
        String authorized = bearer(jwt.issueAccessToken(admin));
        mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, authorized))
                .andExpect(status().isMethodNotAllowed());
        for (String actuator : List.of("metrics", "env", "configprops", "loggers", "heapdump", "threaddump", "shutdown")) {
            mvc.perform(get("/actuator/" + actuator).header(HttpHeaders.AUTHORIZATION, authorized))
                    .andExpect(status().isNotFound());
        }
    }

    @Test
    void rejectsRevokedExpiredAndMismatchedCompanyTokens() throws Exception {
        var company = organization("West");
        var admin = user(company, UserRole.ADMIN, "metrics-admin");
        String oldToken = jwt.issueAccessToken(admin);
        UUID otherCompany = organization("East").getId();
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION,
                        bearer(signed(admin, company.getId(), Instant.now().minusSeconds(180)))))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION,
                        bearer(signed(admin, otherCompany, Instant.now().plusSeconds(180)))))
                .andExpect(status().isForbidden());

        jdbc.update("update app_user set session_version = session_version + 1 where id = ?", admin.getId());
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, bearer(oldToken)))
                .andExpect(status().isForbidden());
    }

    @Test
    void serverUsesTheSharedScopeForAdminsFromIndependentCompanies() throws Exception {
        var north = organization("North");
        var south = organization("South");
        var first = user(north, UserRole.ADMIN, "metrics-north");
        var second = user(south, UserRole.ADMIN, "metrics-south");
        for (AppUser admin : List.of(first, second)) {
            String body = mvc.perform(get(PATH).queryParam("organizationId", south.getId().toString())
                            .header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueAccessToken(admin))))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertSnapshot(json.readTree(body));
            assertThat(body).doesNotContain(north.getId().toString(), south.getId().toString(),
                    first.getEmail(), second.getEmail(), "organizationId");
        }
    }

    private void assertSnapshot(JsonNode body) {
        var fields = new ArrayList<>(READINGS);
        fields.add("observedAt");
        fields.add("scope");
        assertThat(body.properties().stream().map(java.util.Map.Entry::getKey))
                .containsExactlyInAnyOrderElementsOf(fields);
        assertThat(body.path("scope").asText()).isEqualTo("SHARED_PLATFORM");
        assertThat(Instant.parse(body.path("observedAt").asText())).isBeforeOrEqualTo(Instant.now());
        for (String field : READINGS) {
            assertThat(body.path(field).properties().stream().map(java.util.Map.Entry::getKey))
                    .containsExactlyInAnyOrder("status", "value", "unit");
        }
        assertThat(body.at("/backend/status").asText()).isEqualTo("AVAILABLE");
        assertThat(body.at("/database/status").asText()).isEqualTo("NOT_AVAILABLE");
        assertThat(body.at("/database/value").isNull()).isTrue();
        for (String field : List.of("uptimeSeconds", "heapUsedMiB", "heapMaxMiB", "nonHeapUsedMiB",
                "liveThreads", "poolMaxConnections", "collectionLatencyMs")) {
            assertThat(body.at("/" + field + "/status").asText()).as(field).isEqualTo("AVAILABLE");
            assertThat(body.at("/" + field + "/value").isNumber()).as(field).isTrue();
        }
    }

    private Organization organization(String label) {
        return organizations.saveAndFlush(Organization.active("Synthetic Metrics " + label,
                "Metrics " + label, "America/Lima"));
    }

    private AppUser user(Organization organization, UserRole role, String name) {
        String address = name + "@example.test";
        var actor = role == UserRole.SUPER_ADMIN
                ? AppUser.superAdmin(address, "UNUSABLE_FIXTURE", "Synthetic metrics actor")
                : AppUser.organizationUser(organization, address, "UNUSABLE_FIXTURE", "Synthetic metrics actor", role);
        actor.verifyEmail(Instant.now());
        return users.saveAndFlush(actor);
    }

    private String signed(AppUser admin, UUID company, Instant expiry) {
        var claims = JwtClaimsSet.builder().issuer(security.jwt().issuer()).subject(admin.getId().toString())
                .issuedAt(expiry.minusSeconds(600)).expiresAt(expiry)
                .claim("role", "ADMIN").claim("sessionVersion", admin.getSessionVersion())
                .claim("organizationId", company.toString()).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

    private String bearer(String token) {
        return "Bearer " + token;
    }
}
