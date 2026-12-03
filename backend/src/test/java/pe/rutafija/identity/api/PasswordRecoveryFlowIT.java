package pe.rutafija.identity.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import pe.rutafija.fleet.domain.Driver;
import pe.rutafija.fleet.domain.TransportGroup;
import pe.rutafija.fleet.infrastructure.DriverRepository;
import pe.rutafija.fleet.infrastructure.TransportGroupRepository;
import pe.rutafija.identity.application.OtpEmailSender;
import pe.rutafija.identity.domain.AppUser;
import pe.rutafija.identity.domain.UserRole;
import pe.rutafija.identity.infrastructure.AppUserRepository;
import pe.rutafija.identity.infrastructure.PasswordRecoveryStore;
import pe.rutafija.organization.domain.Organization;
import pe.rutafija.organization.infrastructure.OrganizationRepository;
import pe.rutafija.support.ApprovedConductorFixture;
import pe.rutafija.support.NativePostgresIntegrationTest;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"debug=false", "logging.level.root=WARN"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
class PasswordRecoveryFlowIT extends NativePostgresIntegrationTest {
    private static final String BASE = "/api/v1/auth/password-recovery";
    private static final String OLD_PASSWORD = "Synthetic-initial-password-04";
    private static final String NEW_PASSWORD = " Synthetic replacement password 04 ";
    private static final String INVALID = "PASSWORD_RECOVERY_INVALID";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired AppUserRepository users;
    @Autowired OrganizationRepository organizations;
    @Autowired PasswordEncoder encoder;
    @Autowired PasswordRecoveryStore store;
    @Autowired DriverRepository drivers;
    @Autowired TransportGroupRepository groups;
    @Autowired PlatformTransactionManager transactionManager;
    @MockitoBean OtpEmailSender sender;

    private final LinkedBlockingQueue<String> codes = new LinkedBlockingQueue<>();

    @BeforeEach
    void captureCodesWithoutSending() {
        doAnswer(invocation -> {
            codes.add(invocation.getArgument(1));
            return null;
        }).when(sender).sendVerificationCode(anyString(), anyString(), any(Instant.class));
    }

    @Test
    void adminResetsOnceWhileRefreshRacesAndPreviousCredentialsAreRevoked() throws Exception {
        AppUser admin = admin(true);
        MvcResult firstLogin = login(admin, OLD_PASSWORD);
        MvcResult secondLogin = login(admin, OLD_PASSWORD);
        String oldAccess = body(firstLogin).path("accessToken").asText();
        Cookie firstRefresh = firstLogin.getResponse().getCookie("rf_refresh");
        Cookie secondRefresh = secondLogin.getResponse().getCookie("rf_refresh");
        assertThat(firstRefresh).isNotNull();
        assertThat(secondRefresh).isNotNull();
        UUID id = request(admin.getEmail().toUpperCase(Locale.ROOT), "CRM");
        String code = deliveredCode(id);
        assertThat(jdbc.queryForObject("select otp_hash from password_recovery_challenge where id = ?", String.class, id))
                .matches("[0-9a-f]{64}").isNotEqualTo(code);
        String grant = grant(id, code);
        assertThat(jdbc.queryForObject("select reset_token_hash from password_recovery_challenge where id = ?", String.class, id))
                .matches("[0-9a-f]{64}").isNotEqualTo(grant);
        expectInvalid(verify(id, code));
        MvcResult invalidPassword = reset(id, grant, "á".repeat(37));
        assertThat(invalidPassword.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(invalidPassword).path("code").asText()).isEqualTo("PASSWORD_RECOVERY_PASSWORD_POLICY");

        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var rotate = executor.submit(() -> { start.await(); return refresh(firstRefresh); });
            var left = executor.submit(() -> { start.await(); return reset(id, grant, NEW_PASSWORD); });
            var right = executor.submit(() -> { start.await(); return reset(id, grant, NEW_PASSWORD); });
            start.countDown();
            assertThat(left.get(15, TimeUnit.SECONDS).getResponse().getStatus())
                    .isIn(204, 400);
            assertThat(new int[]{
                    left.get().getResponse().getStatus(),
                    right.get(15, TimeUnit.SECONDS).getResponse().getStatus()
            }).containsExactlyInAnyOrder(204, 400);
            MvcResult rotation = rotate.get(15, TimeUnit.SECONDS);
            if (rotation.getResponse().getStatus() == 200) {
                Cookie successor = rotation.getResponse().getCookie("rf_refresh");
                assertThat(successor).isNotNull();
                assertThat(refresh(successor).getResponse().getStatus()).isEqualTo(401);
                assertRevokedAccess(body(rotation).path("accessToken").asText());
            } else {
                assertThat(rotation.getResponse().getStatus()).isEqualTo(401);
            }
        }

        assertRevokedAccess(oldAccess);
        assertThat(refresh(secondRefresh).getResponse().getStatus()).isEqualTo(401);
        assertThat(login(admin, OLD_PASSWORD).getResponse().getStatus()).isEqualTo(401);
        assertThat(login(admin, NEW_PASSWORD.strip()).getResponse().getStatus()).isEqualTo(401);
        assertThat(login(admin, NEW_PASSWORD).getResponse().getStatus()).isEqualTo(200);
        AppUser after = users.findById(admin.getId()).orElseThrow();
        assertThat(after.getRole()).isEqualTo(UserRole.ADMIN);
        assertThat(after.getEmail()).isEqualTo(admin.getEmail());
        assertThat(after.getOrganizationId()).isEqualTo(admin.getOrganizationId());
        assertThat(after.getEmailVerifiedAt()).isEqualTo(admin.getEmailVerifiedAt());
        assertThat(after.getSessionVersion()).isEqualTo(1);
        assertThat(count("select count(*) from audit_event where action = 'PASSWORD_RECOVERY_COMPLETED'")).isEqualTo(1);
    }

    @Test
    void staleAdministrativeSnapshotCannotRestoreConductorCredentials() throws Exception {
        AppUser administrator = admin(true);
        Organization organization = organizations.findById(administrator.getOrganizationId()).orElseThrow();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        TransportGroup group = groups.save(TransportGroup.active(organization, "Group " + suffix, "Synthetic"));
        AppUser conductor = AppUser.organizationUser(organization, "driver." + suffix + "@rutafija.test",
                encoder.encode(OLD_PASSWORD), "Synthetic conductor", UserRole.CONDUCTOR);
        conductor.verifyEmail(Instant.now());
        users.save(conductor);
        Driver driver = drivers.saveAndFlush(Driver.register(organization, conductor, group,
                "Synthetic conductor", "999111222", "DNI", "REC-" + suffix, "LIC-" + suffix));
        ApprovedConductorFixture.recordHistoricalApproval(jdbc, administrator, conductor, driver);
        UUID challengeId = request(conductor.getEmail(), "MOBILE");
        String grant = grant(challengeId, deliveredCode(challengeId));

        CountDownLatch loadedSnapshot = new CountDownLatch(1);
        CountDownLatch allowDeactivation = new CountDownLatch(1);
        var transaction = new TransactionTemplate(transactionManager);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var deactivation = executor.submit(() -> transaction.executeWithoutResult(status -> {
                AppUser stale = users.findByIdAndOrganization_Id(conductor.getId(), organization.getId()).orElseThrow();
                loadedSnapshot.countDown();
                awaitLatch(allowDeactivation);
                stale.deactivate();
            }));
            try {
                assertThat(loadedSnapshot.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(reset(challengeId, grant, NEW_PASSWORD).getResponse().getStatus()).isEqualTo(204);
            } finally {
                allowDeactivation.countDown();
            }
            deactivation.get(15, TimeUnit.SECONDS);
        }

        AppUser after = users.findById(conductor.getId()).orElseThrow();
        assertThat(after.isActive()).isFalse();
        assertThat(after.getSessionVersion()).isEqualTo(1);
        assertThat(encoder.matches(NEW_PASSWORD, after.getPasswordHash())).isTrue();
        assertThat(encoder.matches(OLD_PASSWORD, after.getPasswordHash())).isFalse();
    }

    @Test
    void pendingAndRejectedDeliveryNeverEnableVerification() throws Exception {
        AppUser admin = admin(true);
        CountDownLatch reject = new CountDownLatch(1);
        CountDownLatch providerDone = new CountDownLatch(1);
        doAnswer(invocation -> {
            codes.add(invocation.getArgument(1));
            reject.await(5, TimeUnit.SECONDS);
            providerDone.countDown();
            throw new IllegalStateException("Synthetic delivery failure");
        }).when(sender).sendVerificationCode(anyString(), anyString(), any(Instant.class));

        UUID id = request(admin.getEmail(), "CRM");
        try {
            String code = codes.poll(5, TimeUnit.SECONDS);
            assertThat(code).isNotNull();
            expectInvalid(verify(id, code));
            reject.countDown();
            assertThat(providerDone.await(5, TimeUnit.SECONDS)).isTrue();
            expectInvalid(verify(id, code));
            assertThat(jdbc.queryForObject("select delivered from password_recovery_challenge where id = ?", Boolean.class, id))
                    .isFalse();
            assertThat(count("select count(*) from password_recovery_limit where scope = 'otp-failure'")).isZero();
        } finally {
            reject.countDown();
        }
    }

    @Test
    void rateLimitsAndExpiriesRemainPersistentWithoutExposingEligibility() throws Exception {
        AppUser admin = admin(true);
        mvc.perform(post(BASE + "/request").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", admin.getEmail(), "platform", 0))))
                .andExpect(status().isBadRequest());
        UUID first = request(admin.getEmail(), "CRM");
        String firstCode = deliveredCode(first);
        jdbc.update("update password_recovery_challenge set otp_expires_at = now() - interval '1 second' where id = ?", first);
        expectInvalid(verify(first, firstCode));
        UUID second = request(admin.getEmail(), "CRM");
        String secondCode = deliveredCode(second);
        expectInvalid(verify(second, differentCode(secondCode)));
        UUID third = request(admin.getEmail(), "CRM");
        String thirdCode = deliveredCode(third);
        UUID limited = request(admin.getEmail(), "CRM");
        UUID wrongPlatform = request(admin(true).getEmail(), "MOBILE");
        UUID unverified = request(admin(false).getEmail(), "CRM");
        UUID unknown = request("unknown.password-recovery@rutafija.test", "CRM");

        expectInvalid(verify(limited, thirdCode));
        expectInvalid(verify(wrongPlatform, thirdCode));
        expectInvalid(verify(unverified, thirdCode));
        expectInvalid(verify(unknown, thirdCode));
        expectInvalid(verify(second, secondCode));
        expectInvalid(verify(third, differentCode(thirdCode)));
        expectInvalid(verify(third, thirdCode));
        assertThat(count("select count(*) from password_recovery_limit where scope = 'otp-failure' and attempts = 2"))
                .isEqualTo(1);
        assertThat(count("select count(*) from password_recovery_challenge"))
                .isEqualTo(1);
    }

    @Test
    void newerDeliverySupersedesLateOtpAndPreservesVerifiedGrantUntilReset() throws Exception {
        AppUser admin = admin(true);
        UUID first = request(admin.getEmail(), "CRM");
        String firstGrant = grant(first, deliveredCode(first));

        CountDownLatch releaseOlder = new CountDownLatch(1);
        CountDownLatch olderReturned = new CountDownLatch(1);
        AtomicInteger sends = new AtomicInteger();
        doAnswer(invocation -> {
            if (sends.incrementAndGet() == 1) {
                codes.add(invocation.getArgument(1));
                releaseOlder.await(5, TimeUnit.SECONDS);
                olderReturned.countDown();
            } else {
                codes.add(invocation.getArgument(1));
            }
            return null;
        }).when(sender).sendVerificationCode(anyString(), anyString(), any(Instant.class));

        UUID older = request(admin.getEmail(), "CRM");
        try {
            String olderCode = codes.poll(5, TimeUnit.SECONDS);
            assertThat(olderCode).matches("[0-9]{6}");
            UUID latest = request(admin.getEmail(), "CRM");
            String latestCode = deliveredCode(latest);
            releaseOlder.countDown();
            assertThat(olderReturned.await(5, TimeUnit.SECONDS)).isTrue();
            expectInvalid(verify(older, olderCode));
            String secondGrant = grant(latest, latestCode);
            assertThat(reset(first, firstGrant, NEW_PASSWORD).getResponse().getStatus()).isEqualTo(204);
            expectInvalid(reset(latest, secondGrant, OLD_PASSWORD));
        } finally {
            releaseOlder.countDown();
        }
    }

    @Test
    void spoofedForwardingCannotRotateTheSocketPeerLimit() throws Exception {
        for (int attempt = 1; attempt <= 17; attempt++) {
            mvc.perform(post(BASE + "/request")
                            .header("X-Forwarded-For", "198.51.100." + attempt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("email",
                                    "missing." + attempt + "@rutafija.test", "platform", "CRM"))))
                    .andExpect(status().isAccepted()).andExpect(jsonPath("$.challengeId").isString());
        }
        assertThat(count("select count(*) from password_recovery_limit where scope = 'send-peer' and attempts = 15"))
                .isEqualTo(1);
        assertThat(count("select count(*) from password_recovery_limit where scope = 'send-identity'"))
                .isEqualTo(15);
        assertThat(count("select count(*) from password_recovery_limit where scope = 'send-global' and attempts = 17"))
                .isEqualTo(1);
    }

    @Test
    void sendWindowDoesNotAllowBoundaryBurstOrMoveBackward() {
        Instant start = Instant.parse("2026-12-02T00:00:00Z");
        String key = "0".repeat(64);
        Duration window = Duration.ofHours(1);
        assertThat(store.reserveSend(key, 3, window, start)).isEqualTo(1);
        assertThat(store.reserveSend(key, 3, window, start.plus(Duration.ofMinutes(59)))).isEqualTo(2);
        assertThat(store.reserveSend(key, 3, window, start.plus(Duration.ofMinutes(58)))).isEqualTo(3);
        assertThat(store.reserveSend(key, 3, window, start.plus(Duration.ofMinutes(60)))).isZero();
        assertThat(store.reserveSend(key, 3, window, start.plus(Duration.ofMinutes(118)).plusSeconds(59))).isZero();
        assertThat(store.reserveSend(key, 3, window, start.plus(Duration.ofMinutes(119)))).isEqualTo(1);
    }

    @Test
    void superAdminGrantRequiresCurrentIdentityAndExpires() throws Exception {
        AppUser owner = AppUser.superAdmin("owner.password-recovery@rutafija.test",
                encoder.encode(OLD_PASSWORD), "Synthetic owner");
        owner.verifyEmail(Instant.now().minusSeconds(10));
        users.save(owner);
        UUID expired = request(owner.getEmail(), "CRM");
        String expiredGrant = grant(expired, deliveredCode(expired));
        jdbc.update("update password_recovery_challenge set reset_expires_at = now() - interval '1 second' where id = ?", expired);
        expectInvalid(reset(expired, expiredGrant, NEW_PASSWORD));

        UUID previousIdentity = request(owner.getEmail(), "CRM");
        String previousGrant = grant(previousIdentity, deliveredCode(previousIdentity));
        AppUser changed = users.findById(owner.getId()).orElseThrow();
        changed.completeSuperAdminRecovery("changed.password-recovery@rutafija.test",
                encoder.encode(OLD_PASSWORD), Instant.now());
        users.save(changed);
        expectInvalid(reset(previousIdentity, previousGrant, NEW_PASSWORD));
        UUID fresh = request(changed.getEmail(), "CRM");
        String freshGrant = grant(fresh, deliveredCode(fresh));
        assertThat(reset(fresh, freshGrant, NEW_PASSWORD).getResponse().getStatus()).isEqualTo(204);
        AppUser after = users.findById(owner.getId()).orElseThrow();
        assertThat(after.getRole()).isEqualTo(UserRole.SUPER_ADMIN);
        assertThat(after.getEmail()).isEqualTo(changed.getEmail());
        assertThat(after.getSessionVersion()).isEqualTo(2);
    }

    private AppUser admin(boolean verified) {
        String suffix = UUID.randomUUID().toString();
        Organization organization = organizations.save(Organization.active("Synthetic " + suffix, "Synthetic", "America/Lima"));
        AppUser admin = AppUser.organizationUser(organization, "admin." + suffix + "@rutafija.test",
                encoder.encode(OLD_PASSWORD), "Synthetic admin", UserRole.ADMIN);
        if (verified) {
            admin.verifyEmail(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        }
        return users.save(admin);
    }

    private UUID request(String email, String platform) throws Exception {
        var result = mvc.perform(post(BASE + "/request").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", email, "platform", platform))))
                .andExpect(status().isAccepted()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andReturn();
        JsonNode payload = body(result);
        assertThat(payload.size()).isEqualTo(1);
        return UUID.fromString(payload.path("challengeId").asText());
    }

    private String deliveredCode(UUID id) throws Exception {
        String code = codes.poll(5, TimeUnit.SECONDS);
        assertThat(code).matches("[0-9]{6}");
        long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < timeout) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("select delivered from password_recovery_challenge where id = ?",
                    Boolean.class, id))) {
                return code;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Synthetic provider acknowledgment was not recorded");
    }

    private MvcResult verify(UUID id, String code) throws Exception {
        return call("/verify", Map.of("challengeId", id, "code", code));
    }

    private String grant(UUID id, String code) throws Exception {
        MvcResult verified = verify(id, code);
        assertThat(verified.getResponse().getStatus()).isEqualTo(200);
        assertThat(verified.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(verified.getResponse().getHeader(HttpHeaders.SET_COOKIE)).isNull();
        JsonNode payload = body(verified);
        assertThat(payload.size()).isEqualTo(1);
        return payload.path("resetToken").asText();
    }

    private MvcResult reset(UUID id, String grant, String password) throws Exception {
        return call("/reset", Map.of("challengeId", id, "resetToken", grant, "newPassword", password));
    }

    private MvcResult call(String path, Map<String, ?> payload) throws Exception {
        return mvc.perform(post(BASE + path).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(payload))).andReturn();
    }

    private MvcResult login(AppUser user, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("email", user.getEmail(), "password", password)))).andReturn();
    }

    private MvcResult refresh(Cookie token) throws Exception {
        return mvc.perform(post("/api/v1/auth/refresh").cookie(token)).andReturn();
    }

    private void assertRevokedAccess(String token) throws Exception {
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_TOKEN_INVALID"));
    }

    private void expectInvalid(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        assertThat(body(result).path("code").asText()).isEqualTo(INVALID);
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for the credential update");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Administrative write was interrupted", exception);
        }
    }

    private static String differentCode(String code) {
        return "000000".equals(code) ? "111111" : "000000";
    }
}
