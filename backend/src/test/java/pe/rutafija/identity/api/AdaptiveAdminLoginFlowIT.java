package pe.rutafija.identity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import pe.rutafija.identity.domain.AppUser;
import pe.rutafija.identity.domain.UserRole;
import pe.rutafija.identity.infrastructure.AppUserRepository;
import pe.rutafija.organization.domain.Organization;
import pe.rutafija.organization.infrastructure.OrganizationRepository;

import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(properties = {"debug=false", "spring.flyway.enabled=false", "app.seed.enabled=false",
        "logging.level.root=WARN", "spring.test.mockmvc.print=NONE",
        "app.mobile.maintenance-enabled=false", "app.qualification.maintenance.enabled=false"})
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "RF_O05_FIXTURE", matches = "loopback-55455")
class AdaptiveAdminLoginFlowIT {
    private static final String URL = "jdbc:postgresql://127.0.0.1:55455/rf_o05_fixture";
    private static final String PASSWORD = "Synthetic-O05-Admin-Password";

    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired AppUserRepository users;
    @Autowired OrganizationRepository organizations;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired FixtureClock clock;
    @MockitoBean JavaMailSender mailTransport;
    private final Map<String, String> codes = new ConcurrentHashMap<>();
    private final AtomicInteger deliveries = new AtomicInteger();
    private int fixtureAccounts;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        String password = System.getenv("RF_O05_APP_PASSWORD");
        try (var connection = DriverManager.getConnection(URL, "rf_app", password);
             var query = connection.createStatement();
             var result = query.executeQuery("""
                     SELECT current_database(), current_user, inet_server_addr()::text, inet_server_port(),
                         to_regclass('public.admin_login_adaptive_state') IS NOT NULL
                     """)) {
            if (!result.next() || !"rf_o05_fixture".equals(result.getString(1))
                    || !"rf_app".equals(result.getString(2)) || !"127.0.0.1/32".equals(result.getString(3))
                    || result.getInt(4) != 55455 || !result.getBoolean(5)) {
                throw new IllegalStateException("Isolated O05 PostgreSQL fixture required");
            }
        }
        registry.add("spring.datasource.url", () -> URL);
        registry.add("spring.datasource.username", () -> "rf_app");
        registry.add("spring.datasource.password", () -> password);
        registry.add("spring.flyway.url", () -> URL);
        registry.add("app.security.jwt.secret-base64",
                () -> java.util.Base64.getEncoder().encodeToString(new java.security.SecureRandom().generateSeed(32)));
        registry.add("app.otp.email.provider", () -> "smtp");
        registry.add("app.otp.email.allowed-domains", () -> "gmail.com");
        registry.add("app.otp.email.allowed-recipients", () -> "legacy-o07-recipient@example.test");
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> "1");
        registry.add("spring.mail.username", () -> "synthetic-sender@rutafija.test");
        registry.add("spring.mail.password", () -> "synthetic-only-mail-password");
        registry.add("app.otp.email.allowed-sender", () -> "synthetic-sender@rutafija.test");
    }

    @BeforeEach
    void captureMailInMemory() throws Exception {
        // Keep the pilot quota intact and reuse two named fixtures in this dedicated database.
        try (var connection = DriverManager.getConnection(URL, "rf_migrator", System.getenv("RF_O05_MIGRATOR_PASSWORD"));
             var query = connection.createStatement()) {
            try (var row = query.executeQuery("""
                    SELECT current_database(), inet_server_port(), id FROM o05_fixture_guard.marker
                    """)) {
                if (!row.next() || !"rf_o05_fixture".equals(row.getString(1)) || row.getInt(2) != 55455
                        || !row.getString(3).equals(System.getenv("RF_O05_FIXTURE_ID"))) {
                    throw new IllegalStateException("Synthetic fixture reset refused");
                }
            }
            query.execute("""
                    DELETE FROM admin_login_adaptive_state WHERE user_id IN (
                        SELECT id FROM app_user WHERE email IN ('fixture-o05-1@gmail.com', 'fixture-o05-2@gmail.com')
                    )
                    """);
        }
        clock.offset = Duration.ZERO;
        codes.clear();
        deliveries.set(0);
        when(mailTransport.createMimeMessage())
                .thenAnswer(call -> new MimeMessage(Session.getInstance(new Properties())));
        doAnswer(call -> {
            MimeMessage message = call.getArgument(0);
            String recipient = ((InternetAddress) message.getRecipients(Message.RecipientType.TO)[0]).getAddress();
            Matcher code = Pattern.compile("código de verificación es: (\\d{6})")
                    .matcher(message.getContent().toString());
            if (!code.find()) throw new IllegalStateException("SIMULATED_OTP_MESSAGE_FORMAT_INVALID");
            codes.put(recipient, code.group(1));
            deliveries.incrementAndGet();
            return null;
        }).when(mailTransport).send(any(MimeMessage.class));
    }

    @Test
    void fifthAndTenthCountCompletedSessionsOnlyWithOneUseAndRefresh() throws Exception {
        AppUser admin = account();
        normalLogins(admin, 3);
        MvcResult fourth = login(admin, PASSWORD);
        assertStatus(fourth, 200);
        Cookie cookie = fourth.getResponse().getCookies()[0];
        assertStatus(http.perform(post("/api/v1/auth/refresh").cookie(cookie)).andReturn(), 200);
        assertThat(count(admin)).isEqualTo(4);
        String fifth = challenge(login(admin, PASSWORD));
        assertThat(count(admin)).isEqualTo(4);
        assertStatus(verify(fifth, wrongCode(admin)), 400);
        assertStatus(verify(fifth, codes.get(admin.getEmail())), 200);
        assertStatus(verify(fifth, codes.get(admin.getEmail())), 400);
        normalLogins(admin, 4);
        String tenth = challenge(login(admin, PASSWORD));
        assertThat(count(admin)).isEqualTo(9);
        assertStatus(verify(tenth, codes.get(admin.getEmail())), 200);
        assertThat(count(admin)).isEqualTo(10);
        assertThat(deliveries.get()).isEqualTo(2);
    }

    @Test
    void passwordFailuresCommitAndLimiterIsIndependent() throws Exception {
        AppUser admin = account();
        for (int attempt = 0; attempt < 5; attempt++) assertStatus(login(admin, "incorrect"), 401);
        assertStatus(login(admin, PASSWORD), 429);
        assertThat(failures(admin)).isEqualTo(5);
        assertThat(deliveries.get()).isZero();
        clock.offset = Duration.ofMinutes(6);
        String token = challenge(login(admin, PASSWORD));
        assertStatus(verify(token, wrongCode(admin)), 400);
        assertThat(failures(admin)).isEqualTo(5);
        assertStatus(verify(token, codes.get(admin.getEmail())), 200);
        assertThat(failures(admin)).isZero();
        assertThat(count(admin)).isEqualTo(1);
        assertStatus(login(admin, "incorrect"), 401);
        assertThat(failures(admin)).isEqualTo(1);
        normalLogins(admin, 1);
        assertThat(failures(admin)).isZero();
    }

    @Test
    void abandonedExpiredAndRotatedChallengesDoNotCompleteLogin() throws Exception {
        AppUser admin = account();
        normalLogins(admin, 4);
        String token = challenge(login(admin, PASSWORD));
        assertStatus(login(admin, PASSWORD), 429);
        assertStatus(request("/otp/resend", Map.of("verificationToken", token)), 429);
        clock.offset = Duration.ofMinutes(6);
        assertStatus(verify(token, codes.get(admin.getEmail())), 410);
        MvcResult resend = request("/otp/resend", Map.of("verificationToken", token));
        assertStatus(resend, 200);
        String replacement = body(resend).path("verificationToken").asText();
        assertThat(replacement).isNotEqualTo(token);
        assertStatus(verify(token, codes.get(admin.getEmail())), 400);
        assertThat(count(admin)).isEqualTo(4);
        for (int attempt = 0; attempt < 4; attempt++) assertStatus(verify(replacement, wrongCode(admin)), 400);
        assertStatus(verify(replacement, wrongCode(admin)), 429);
        assertStatus(verify(replacement, codes.get(admin.getEmail())), 429);
        assertThat(count(admin)).isEqualTo(4);
    }

    @Test
    void concurrentRequestsCannotSkipOtpOrRedeemOneTwice() throws Exception {
        AppUser admin = account();
        normalLogins(admin, 4);
        MvcResult[] responses = concurrent(() -> login(admin, PASSWORD));
        assertThat(new int[]{responses[0].getResponse().getStatus(), responses[1].getResponse().getStatus()})
                .containsExactlyInAnyOrder(202, 429);
        String token = challenge(responses[0].getResponse().getStatus() == 202 ? responses[0] : responses[1]);
        MvcResult[] checks = concurrent(() -> verify(token, codes.get(admin.getEmail())));
        assertThat(new int[]{checks[0].getResponse().getStatus(), checks[1].getResponse().getStatus()})
                .containsExactlyInAnyOrder(200, 400);
        assertThat(count(admin)).isEqualTo(5);
        assertThat(deliveries.get()).isEqualTo(1);
    }

    @Test
    void providerFailureIsClosedAndRiskIsIsolated() throws Exception {
        AppUser a = account();
        AppUser b = account();
        normalLogins(a, 4);
        for (int i = 0; i < 5; i++) assertStatus(login(a, "incorrect"), 401);
        clock.offset = Duration.ofMinutes(6);
        doThrow(new MailAuthenticationException("simulated provider failure"))
                .when(mailTransport).send(any(MimeMessage.class));
        MvcResult failed = login(a, PASSWORD);
        assertStatus(failed, 503);
        assertThat(failed.getResponse().getCookies()).isEmpty();
        assertThat(count(a)).isEqualTo(4);
        assertThat(failures(a)).isEqualTo(5);
        assertThat(jdbc.queryForObject("select delivered from admin_login_adaptive_state where user_id=?",
                Boolean.class, a.getId())).isFalse();
        normalLogins(b, 1);
        assertThat(count(b)).isEqualTo(1);
        assertThat(failures(b)).isZero();
    }

    @Test
    void passwordRecoveryInvalidatesOldChallengeButPreservesAdaptiveRequirement() throws Exception {
        AppUser admin = account();
        normalLogins(admin, 4);
        for (int attempt = 0; attempt < 5; attempt++) assertStatus(login(admin, "incorrect"), 401);
        clock.offset = Duration.ofMinutes(6);
        String previous = challenge(login(admin, PASSWORD));
        String previousCode = codes.remove(admin.getEmail());
        assertThat(deliveries.get()).isEqualTo(1);
        MvcResult recovery = request("/password-recovery/request", Map.of("email", admin.getEmail(), "platform", "CRM"));
        assertStatus(recovery, 202);
        String id = body(recovery).path("challengeId").asText();
        for (int i = 0; i < 50 && (!codes.containsKey(admin.getEmail()) || !Boolean.TRUE.equals(
                jdbc.queryForObject("select delivered from password_recovery_challenge where id=?",
                        Boolean.class, UUID.fromString(id)))); i++) Thread.sleep(100);
        String recoveryCode = codes.get(admin.getEmail());
        assertThat(recoveryCode).isNotNull();
        assertStatus(verify(id, recoveryCode), 400);
        MvcResult grant = request("/password-recovery/verify", Map.of("challengeId", id, "code", recoveryCode));
        assertStatus(grant, 200);
        String replacement = "Synthetic-O05-Reset-Password";
        assertStatus(request("/password-recovery/reset", Map.of("challengeId", id, "resetToken",
                body(grant).path("resetToken").asText(), "newPassword", replacement)), 204);
        assertStatus(verify(previous, previousCode), 400);
        assertThat(failures(admin)).isEqualTo(5);
        clock.offset = Duration.ofMinutes(8);
        String current = challenge(login(admin, replacement));
        assertStatus(verify(current, codes.get(admin.getEmail())), 200);
        assertThat(count(admin)).isEqualTo(5);
        assertThat(failures(admin)).isZero();
    }

    @Test
    void superAdminHasNoAdaptiveCounterOrPeriodicChallenge() throws Exception {
        String email = "fixture-o05-owner@gmail.com";
        AppUser admin = users.findByEmailIgnoreCase(email).orElseGet(() -> {
            AppUser owner = AppUser.superAdmin(email, encoder.encode(PASSWORD), "Synthetic super admin");
            owner.verifyEmail(clock.instant());
            return users.save(owner);
        });
        normalLogins(admin, 6);
        assertThat(jdbc.queryForObject("select count(*) from admin_login_adaptive_state where user_id=?",
                Long.class, admin.getId())).isZero();
        assertThat(deliveries.get()).isZero();
    }

    private AppUser account() {
        int number = ++fixtureAccounts;
        if (number > 2) throw new IllegalStateException("Only two dedicated ADMIN fixtures are permitted");
        String email = "fixture-o05-" + number + "@gmail.com";
        return users.findByEmailIgnoreCase(email).map(user -> {
            user.resetPasswordWithVerifiedEmail(encoder.encode(PASSWORD));
            return users.save(user);
        }).orElseGet(() -> {
            Organization org = organizations.save(Organization.active("O05 fixture " + UUID.randomUUID(), "O05 fixture", "America/Lima"));
            AppUser user = AppUser.organizationUser(org, email, encoder.encode(PASSWORD), "Synthetic O05", UserRole.ADMIN);
            user.verifyEmail(clock.instant());
            return users.save(user);
        });
    }

    private void normalLogins(AppUser admin, int times) throws Exception {
        for (int i = 0; i < times; i++) assertStatus(login(admin, PASSWORD), 200);
    }

    private MvcResult login(AppUser user, String password) throws Exception {
        return request("/login", Map.of("email", user.getEmail(), "password", password));
    }

    private MvcResult verify(String token, String code) throws Exception {
        return request("/otp/verify", Map.of("verificationToken", token, "code", code));
    }

    private MvcResult request(String route, Map<String, String> body) throws Exception {
        return http.perform(post("/api/v1/auth" + route).contentType("application/json")
                .content(json.writeValueAsString(body))).andReturn();
    }

    private String challenge(MvcResult result) throws Exception {
        assertStatus(result, 202);
        assertThat(result.getResponse().getCookies()).isEmpty();
        JsonNode response = body(result);
        assertThat(response.hasNonNull("accessToken")).isFalse();
        assertThat(response.path("emailVerificationRequired").asBoolean()).isTrue();
        return response.path("verification").path("verificationToken").asText();
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private String wrongCode(AppUser user) {
        return "000000".equals(codes.get(user.getEmail())) ? "000001" : "000000";
    }

    private long count(AppUser user) {
        return jdbc.queryForObject("select completed_logins from admin_login_adaptive_state where user_id=?",
                Long.class, user.getId());
    }

    private int failures(AppUser user) {
        return jdbc.queryForObject("select failed_logins from admin_login_adaptive_state where user_id=?",
                Integer.class, user.getId());
    }

    private static void assertStatus(MvcResult result, int status) {
        assertThat(result.getResponse().getStatus()).isEqualTo(status);
    }

    private MvcResult[] concurrent(java.util.concurrent.Callable<MvcResult> call) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { latch.await(); return call.call(); });
            var second = pool.submit(() -> { latch.await(); return call.call(); });
            latch.countDown();
            return new MvcResult[]{first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)};
        }
    }

    @TestConfiguration
    static class FixtureConfiguration {
        @Bean @Primary FixtureClock fixtureClock() { return new FixtureClock(); }
    }

    static final class FixtureClock extends Clock {
        volatile Duration offset = Duration.ZERO;
        @Override public Instant instant() { return Instant.now().plus(offset); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
}
