package pe.rutafija.identity.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import pe.rutafija.identity.domain.AppUser;
import pe.rutafija.identity.domain.UserRole;
import pe.rutafija.invitation.application.InvitationCodeHasher;
import pe.rutafija.organization.domain.Organization;
import pe.rutafija.organization.infrastructure.OrganizationRepository;
import pe.rutafija.support.NativePostgresIntegrationTest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "app.otp.email.provider=brevo",
        "app.otp.email.brevo.api-key=synthetic-key",
        "app.otp.email.brevo.sender-email=sender@example.test"
})
class BrevoConductorOnboardingIT extends NativePostgresIntegrationTest {
    private static final String RECIPIENT = "brevo.onboarding@example.test";
    private static final String INVITATION = "004207";
    private static final ObjectMapper HTTP_JSON = new ObjectMapper();
    private static final AtomicReference<String> OTP = new AtomicReference<>();
    private static final AtomicInteger STATUS = new AtomicInteger();
    private static final AtomicInteger REQUESTS = new AtomicInteger();
    private static HttpServer server;
    private static BrevoOtpEmailSender sender;

    @TestBean(methodName = "localBrevo", enforceOverride = true)
    BrevoOtpEmailSender brevoOtpEmailSender;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired OrganizationRepository organizations;
    @Autowired AppUserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired InvitationCodeHasher invitations;

    @BeforeEach
    void prepareInvitation() {
        OTP.set(null);
        REQUESTS.set(0);
        STATUS.set(201);
        var organization = organizations.save(Organization.active("Brevo IT", "Brevo IT", "America/Lima"));
        var admin = AppUser.organizationUser(organization, "admin@example.test",
                passwords.encode("Synthetic-Admin-2026"), "Synthetic Admin", UserRole.ADMIN);
        admin.verifyEmail(Instant.now());
        users.save(admin);
        Instant now = Instant.now();
        jdbc.update("""
                insert into organization_invitation
                    (id, organization_id, issuer_user_id, recipient_email, code_hash, issued_at, expires_at)
                values (?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), organization.getId(), admin.getId(), RECIPIENT,
                invitations.hashCode(INVITATION, RECIPIENT), Timestamp.from(now), Timestamp.from(now.plusSeconds(3600)));
    }

    @Test
    void providerAcceptanceAllowsVerificationAndCreatesOnlyARequestForReview() throws Exception {
        var response = mvc.perform(start())
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.emailSent").value(true))
                .andReturn().getResponse();
        String token = json.readTree(response.getContentAsByteArray()).path("verificationToken").asText();
        assertThat(token).isNotBlank();
        assertThat(OTP.get()).matches("[0-9]{6}");
        assertThat(REQUESTS.get()).isOne();

        mvc.perform(post("/api/v1/onboarding/otp/verify").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("verificationToken", token, "code", OTP.get()))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING_REVIEW"));
        assertThat(jdbc.queryForObject("select count(*) from app_user where email = ?", Integer.class, RECIPIENT))
                .isZero();
        assertThat(REQUESTS.get()).isOne();
    }

    @Test
    void providerRejectionRollsBackTheNewChallengeAndLeavesInvitationUnused() throws Exception {
        STATUS.set(429);
        mvc.perform(start())
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("EMAIL_DELIVERY_FAILED"))
                .andExpect(jsonPath("$.verificationToken").doesNotExist());
        assertThat(REQUESTS.get()).isOne();
        assertThat(jdbc.queryForObject("select count(*) from conductor_onboarding_email_challenge", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("select count(*) from conductor_onboarding_request", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("select used_at from organization_invitation where recipient_email = ?",
                Timestamp.class, RECIPIENT)).isNull();
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder start() throws IOException {
        return post("/api/v1/onboarding/requests").header("Idempotency-Key", "brevo-it-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("email", RECIPIENT, "password", "Synthetic-Applicant-2026",
                        "fullName", "Synthetic Applicant", "phone", "+51999999999", "invitationCode", INVITATION)));
    }

    static BrevoOtpEmailSender localBrevo() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v3/smtp/email", exchange -> {
            try (exchange) {
                REQUESTS.incrementAndGet();
                var message = HTTP_JSON.readTree(exchange.getRequestBody());
                var code = Pattern.compile("([0-9]{6})").matcher(message.path("textContent").asText());
                if (code.find()) {
                    OTP.set(code.group(1));
                }
                byte[] body = "{\"messageId\":\"synthetic-onboarding\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(STATUS.get(), body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v3/smtp/email");
        sender = new BrevoOtpEmailSender(HTTP_JSON, Clock.systemUTC(), uri, Duration.ofSeconds(2),
                Duration.ofSeconds(5), "synthetic-key", "sender@example.test", "", RECIPIENT, 250);
        return sender;
    }

    @AfterAll
    static void closeServer() {
        if (sender != null) {
            sender.close();
            server.stop(0);
        }
    }
}
