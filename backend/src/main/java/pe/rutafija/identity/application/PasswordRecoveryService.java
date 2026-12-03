package pe.rutafija.identity.application;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import pe.rutafija.audit.application.AuditService;
import pe.rutafija.fleet.infrastructure.DriverRepository;
import pe.rutafija.identity.domain.AppUser;
import pe.rutafija.identity.domain.UserRole;
import pe.rutafija.identity.infrastructure.AppUserRepository;
import pe.rutafija.identity.infrastructure.PasswordRecoveryStore;
import pe.rutafija.identity.infrastructure.PasswordRecoveryStore.Challenge;
import pe.rutafija.identity.infrastructure.PasswordRecoveryStore.ChallengeOwner;
import pe.rutafija.identity.infrastructure.RefreshTokenRepository;
import pe.rutafija.pilotquota.application.ConductorProvisioningPolicy;
import pe.rutafija.shared.exception.ApplicationException;
import pe.rutafija.shared.exception.ErrorCode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Service
public class PasswordRecoveryService {
    private static final Logger LOG = LoggerFactory.getLogger(PasswordRecoveryService.class);
    private static final Duration OTP_TTL = Duration.ofMinutes(5);
    private static final Duration GRANT_TTL = Duration.ofMinutes(5);
    private static final Duration SEND_WINDOW = Duration.ofHours(1);
    private static final Duration ATTEMPT_WINDOW = Duration.ofMinutes(30);
    private static final Duration NETWORK_WINDOW = Duration.ofMinutes(1);
    private static final int MAX_SENDS = 3;
    private static final int MAX_FAILURES = 2;
    private static final int MAX_SEND_PEER = 15;
    private static final int MAX_SEND_GLOBAL = 120;
    private static final int MAX_PROOF_PEER = 30;
    private static final int MAX_PROOF_GLOBAL = 240;
    private static final String FAILURE_SCOPE = "otp-failure";

    private final AppUserRepository users;
    private final DriverRepository drivers;
    private final ConductorProvisioningPolicy provisioning;
    private final PasswordRecoveryStore store;
    private final RefreshTokenRepository refreshTokens;
    private final OtpCodeGenerator codes;
    private final OtpCodeHasher hasher;
    private final OpaqueTokenService tokens;
    private final OtpEmailSender sender;
    private final PasswordEncoder passwordEncoder;
    private final AuditService audit;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final ThreadPoolExecutor delivery = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32),
            Thread.ofPlatform().daemon().name("password-recovery-delivery-", 0).factory()
    );

    public PasswordRecoveryService(
            AppUserRepository users,
            DriverRepository drivers,
            ConductorProvisioningPolicy provisioning,
            PasswordRecoveryStore store,
            RefreshTokenRepository refreshTokens,
            OtpCodeGenerator codes,
            OtpCodeHasher hasher,
            OpaqueTokenService tokens,
            OtpEmailSender sender,
            PasswordEncoder passwordEncoder,
            AuditService audit,
            Clock clock,
            PlatformTransactionManager transactions
    ) {
        this.users = users;
        this.drivers = drivers;
        this.provisioning = provisioning;
        this.store = store;
        this.refreshTokens = refreshTokens;
        this.codes = codes;
        this.hasher = hasher;
        this.tokens = tokens;
        this.sender = sender;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactions);
    }

    public UUID request(String email, Platform platform, String peer) {
        UUID challengeId = UUID.randomUUID();
        String normalizedEmail = normalizeEmail(email);
        String identityKey = identityKey(normalizedEmail);
        try {
            Instant now = clock.instant();
            if (allowSend(identityKey, peer, now)) {
                long requestOrder = store.nextRequestOrder();
                delivery.execute(() -> deliver(challengeId, normalizedEmail, platform, identityKey, requestOrder, now));
            }
        } catch (RejectedExecutionException ignored) {
            // The public response is uniform. A task rejected here creates no usable challenge.
        } catch (DataAccessException ignored) {
            LOG.warn("Password recovery request could not be recorded");
        }
        return challengeId;
    }

    public String verify(UUID challengeId, String code, String peer) {
        if (!allowProof(peer)) {
            throw invalid();
        }
        String grant = transaction.execute(status -> verifyLocked(challengeId, code));
        if (grant == null) {
            throw invalid();
        }
        return grant;
    }

    public void reset(UUID challengeId, String resetToken, String newPassword, String peer) {
        if (!allowProof(peer) || !tokens.isWebRefreshToken(resetToken)) {
            throw invalid();
        }
        boolean changed = Boolean.TRUE.equals(transaction.execute(status -> {
            ChallengeOwner owner = store.findOwner(challengeId).orElse(null);
            if (owner == null) {
                return false;
            }
            AppUser user = users.findByIdForUpdate(owner.userId()).orElse(null);
            Challenge challenge = store.lock(challengeId).orElse(null);
            Instant now = clock.instant();
            if (!matchesAccount(challenge, user) || challenge.resetTokenHash() == null
                    || !challenge.resetExpiresAt().isAfter(now)
                    || !equalHash(challenge.resetTokenHash(), credentialHash("grant", challengeId, resetToken))) {
                return false;
            }
            checkPassword(newPassword);
            user.resetPasswordWithVerifiedEmail(passwordEncoder.encode(newPassword));
            int revoked = refreshTokens.revokeActiveByUserId(user.getId(), now);
            store.delete(challengeId);
            audit.record(user, "PASSWORD_RECOVERY_COMPLETED", Map.of("revokedSessions", revoked));
            return true;
        }));
        if (!changed) {
            throw invalid();
        }
    }

    private String verifyLocked(UUID challengeId, String code) {
        ChallengeOwner owner = store.findOwner(challengeId).orElse(null);
        if (owner == null) {
            return null;
        }
        // User first, challenge second: serializes failures across every outstanding request.
        AppUser user = users.findByIdForUpdate(owner.userId()).orElse(null);
        Challenge challenge = store.lock(challengeId).orElse(null);
        Instant now = clock.instant();
        if (!matchesAccount(challenge, user) || !challenge.delivered() || challenge.otpHash() == null
                || !challenge.otpExpiresAt().isAfter(now)
                || store.exhausted(FAILURE_SCOPE, owner.identityKey(), MAX_FAILURES, now)) {
            return null;
        }
        if (code == null || code.length() != 6 || !code.matches("[0-9]{6}")
                || !equalHash(challenge.otpHash(), credentialHash("otp", challengeId, code))) {
            store.recordFailure(FAILURE_SCOPE, owner.identityKey(), MAX_FAILURES, ATTEMPT_WINDOW, now);
            return null;
        }
        String grant = tokens.generate();
        store.replaceOtpWithGrant(challengeId, credentialHash("grant", challengeId, grant), now.plus(GRANT_TTL));
        return grant;
    }

    private boolean allowSend(String identityKey, String peer, Instant now) {
        int global = store.consume("send-global", "all", MAX_SEND_GLOBAL, NETWORK_WINDOW, now);
        if (global == 1) {
            store.purgeExpired(now);
        }
        return global > 0
                && store.consume("send-peer", peerKey(peer), MAX_SEND_PEER, NETWORK_WINDOW, now) > 0
                && store.reserveSend(identityKey, MAX_SENDS, SEND_WINDOW, now) > 0
                && !store.exhausted(FAILURE_SCOPE, identityKey, MAX_FAILURES, now);
    }

    private boolean allowProof(String peer) {
        Instant now = clock.instant();
        return store.consume("proof-global", "all", MAX_PROOF_GLOBAL, NETWORK_WINDOW, now) > 0
                && store.consume("proof-peer", peerKey(peer), MAX_PROOF_PEER, NETWORK_WINDOW, now) > 0;
    }

    private void deliver(UUID challengeId, String email, Platform platform, String identityKey,
                         long requestOrder, Instant requestedAt) {
        try {
            Instant issuedAt = clock.instant();
            if (!requestedAt.plus(OTP_TTL).isAfter(issuedAt)) {
                return;
            }
            String code = codes.generate();
            Instant expiresAt = issuedAt.plus(OTP_TTL);
            UUID recipient = transaction.execute(status -> {
                AppUser user = users.findIdByNormalizedEmail(email)
                        .flatMap(users::findByIdForUpdate)
                        .orElse(null);
                if (!eligible(user, platform) || !email.equals(normalizeEmail(user.getEmail())) || !expiresAt.isAfter(clock.instant())
                        || store.exhausted(FAILURE_SCOPE, identityKey, MAX_FAILURES, clock.instant())
                        || store.hasNewerDelivery(user.getId(), requestOrder)) {
                    return null;
                }
                store.insert(new Challenge(
                        challengeId, user.getId(), requestOrder, identityKey, platform.name(), user.getSessionVersion(),
                        user.getEmailVerifiedAt(), credentialHash("otp", challengeId, code), expiresAt,
                        false, null, null
                ));
                return user.getId();
            });
            if (recipient != null) {
                sender.sendVerificationCode(email, code, expiresAt);
                transaction.executeWithoutResult(status -> activate(challengeId, recipient));
            }
        } catch (RuntimeException ignored) {
            // Provider failure, crash or expiry cannot enable a challenge. Retention removes pending rows.
            LOG.warn("Password recovery delivery could not be completed");
        }
    }

    private void activate(UUID challengeId, UUID userId) {
        AppUser user = users.findByIdForUpdate(userId).orElse(null);
        Challenge challenge = store.lock(challengeId).orElse(null);
        if (matchesAccount(challenge, user) && challenge.otpExpiresAt().isAfter(clock.instant())
                && !store.hasNewerDelivery(userId, challenge.requestOrder())) {
            store.activateAndSupersede(challenge);
        }
    }

    private boolean matchesAccount(Challenge challenge, AppUser user) {
        return challenge != null && eligible(user, Platform.valueOf(challenge.platform()))
                && user.getSessionVersion() == challenge.sessionVersion()
                && user.getEmailVerifiedAt().equals(challenge.emailVerifiedAt())
                && identityKey(user.getEmail()).equals(challenge.identityKey());
    }

    private boolean eligible(AppUser user, Platform platform) {
        if (user == null || !user.isActive() || !user.isEmailVerified()
                || (user.getOrganization() != null && !user.getOrganization().isActive())) {
            return false;
        }
        if (platform == Platform.CRM) {
            return user.getRole() == UserRole.ADMIN || user.getRole() == UserRole.SUPER_ADMIN;
        }
        if (user.getRole() != UserRole.CONDUCTOR) {
            return false;
        }
        return drivers.findByUser_Id(user.getId())
                .filter(driver -> Objects.equals(driver.getOrganizationId(), user.getOrganizationId()))
                .map(driver -> {
                    try {
                        provisioning.requireApproved(user.getId(), user.getOrganizationId(), driver.getId());
                        return true;
                    } catch (ApplicationException rejected) {
                        return false;
                    }
                }).orElse(false);
    }

    private String identityKey(String email) {
        return hasher.passwordRecoveryHash("identity", normalizeEmail(email));
    }

    private static String normalizeEmail(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    private String peerKey(String peer) {
        return hasher.passwordRecoveryHash("peer", Objects.toString(peer, ""));
    }

    private String credentialHash(String purpose, UUID challengeId, String value) {
        return hasher.passwordRecoveryHash(purpose, challengeId + ":" + value);
    }

    private static boolean equalHash(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII));
    }

    private static void checkPassword(String password) {
        if (password == null || password.length() < 12 || password.length() > 72 || password.isBlank()
                || !StandardCharsets.UTF_8.newEncoder().canEncode(password)
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApplicationException(HttpStatus.BAD_REQUEST, ErrorCode.PASSWORD_RECOVERY_PASSWORD_POLICY,
                    "Usa una contraseña de al menos 12 caracteres y hasta 72 bytes en UTF-8.");
        }
    }

    private static ApplicationException invalid() {
        return new ApplicationException(HttpStatus.BAD_REQUEST, ErrorCode.PASSWORD_RECOVERY_INVALID,
                "No se pudo validar la recuperación. Solicita un código nuevo e inténtalo nuevamente.");
    }

    @PreDestroy
    void stopDelivery() {
        delivery.shutdownNow();
    }

    public enum Platform {
        CRM, MOBILE
    }
}
