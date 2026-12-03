package pe.rutafija.identity.application;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import pe.rutafija.identity.domain.AppUser;
import pe.rutafija.identity.domain.UserRole;
import pe.rutafija.identity.infrastructure.AppUserRepository;
import pe.rutafija.shared.exception.ApplicationException;
import pe.rutafija.shared.exception.ErrorCode;
import pe.rutafija.shared.exception.RateLimitExceededException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Service
public class AdaptiveAdminLogin {

    private static final String PREFIX = "al1.";
    private static final int THRESHOLD = 5;
    private static final int MAX_SENDS = 3;
    private static final Duration COOLDOWN = Duration.ofMinutes(1);

    private final JdbcTemplate jdbc;
    private final AppUserRepository users;
    private final OpaqueTokenService tokens;
    private final OtpCodeGenerator codes;
    private final OtpCodeHasher hasher;
    private final OtpEmailSender sender;
    private final Clock clock;

    public AdaptiveAdminLogin(JdbcTemplate jdbc, AppUserRepository users, OpaqueTokenService tokens,
                              OtpCodeGenerator codes, OtpCodeHasher hasher, OtpEmailSender sender, Clock clock) {
        this.jdbc = jdbc;
        this.users = users;
        this.tokens = tokens;
        this.codes = codes;
        this.hasher = hasher;
        this.sender = sender;
        this.clock = clock;
    }

    public static boolean isAdaptive(String token) {
        return token != null && token.startsWith(PREFIX);
    }

    // AuthService holds the same app_user lock used by password recovery and session issuance.
    void recordFailure(AppUser user) {
        jdbc.update("""
                INSERT INTO admin_login_adaptive_state (user_id, failed_logins) VALUES (?, 1)
                ON CONFLICT (user_id) DO UPDATE
                SET failed_logins = least(5, admin_login_adaptive_state.failed_logins + 1)
                """, user.getId());
    }

    Delivery beforeSession(AppUser user) {
        jdbc.update("INSERT INTO admin_login_adaptive_state (user_id) VALUES (?) ON CONFLICT DO NOTHING", user.getId());
        State state = state(user.getId());
        if ((state.completed() % THRESHOLD) == THRESHOLD - 1 || state.failures() >= THRESHOLD) {
            return reserve(user, state);
        }
        completed(user);
        return null;
    }

    Delivery resend(String token) {
        AppUser user = lockedUser(token);
        State state = requireChallenge(user, token);
        if (state.wrongCodes() >= THRESHOLD) {
            throw new EmailOtpCodeRejectedException(true);
        }
        return reserve(user, state);
    }

    AppUser verify(String token, String code) {
        AppUser user = lockedUser(token);
        State state = requireChallenge(user, token);
        if (!Instant.now(clock).isBefore(state.expires())) {
            throw new ApplicationException(HttpStatus.GONE, ErrorCode.EMAIL_OTP_EXPIRED,
                    "El código venció. Solicita un nuevo código o vuelve al inicio de sesión.");
        }
        if (state.wrongCodes() >= THRESHOLD) {
            throw new EmailOtpCodeRejectedException(true);
        }
        if (!state.delivered() || !MessageDigest.isEqual(state.codeHash().getBytes(StandardCharsets.US_ASCII),
                hasher.adaptiveLoginHash(user.getId(), token, code).getBytes(StandardCharsets.US_ASCII))) {
            int attempts = state.wrongCodes() + 1;
            jdbc.update("UPDATE admin_login_adaptive_state SET wrong_codes = ? WHERE user_id = ?", attempts, user.getId());
            throw new EmailOtpCodeRejectedException(attempts >= THRESHOLD);
        }
        completed(user);
        return user;
    }

    // The caller invokes this after the transaction reserving the challenge commits.
    public EmailOtpTicket deliver(Delivery delivery) {
        sender.sendVerificationCode(delivery.email, delivery.code, delivery.expires);
        if (jdbc.update("""
                UPDATE admin_login_adaptive_state SET delivered = true
                WHERE user_id = ? AND token_hash = ? AND otp_expires_at > ?
                """, delivery.userId, tokens.hash(delivery.token), Timestamp.from(Instant.now(clock))) != 1) {
            throw invalid();
        }
        return new EmailOtpTicket(delivery.token, delivery.expires,
                delivery.sentAt.plus(EmailOtpService.CHALLENGE_TTL), true);
    }

    private void completed(AppUser user) {
        jdbc.update("""
                UPDATE admin_login_adaptive_state
                SET completed_logins = completed_logins + 1, failed_logins = 0,
                    token_hash = NULL, code_hash = NULL, session_version = NULL, otp_expires_at = NULL,
                    delivered = false, wrong_codes = 0
                WHERE user_id = ?
                """, user.getId());
    }

    private Delivery reserve(AppUser user, State state) {
        Instant now = Instant.now(clock);
        Instant started = state.windowStarted();
        boolean newWindow = state.sentAt() == null || !now.isBefore(state.sentAt().plus(EmailOtpService.SEND_WINDOW));
        Instant retryAt = state.tokenHash() == null ? now : state.sentAt().plus(COOLDOWN);
        if (!newWindow && (state.sent() >= MAX_SENDS || state.wrongCodes() >= THRESHOLD)) {
            retryAt = state.sentAt().plus(EmailOtpService.SEND_WINDOW);
        }
        if (now.isBefore(retryAt)) {
            throw new RateLimitExceededException(Math.max(1, Duration.between(now, retryAt).toSeconds() + 1));
        }
        String token = PREFIX + tokens.generate();
        String code = codes.generate();
        Instant expires = now.plus(EmailOtpService.OTP_TTL);
        jdbc.update("""
                UPDATE admin_login_adaptive_state
                SET token_hash = ?, code_hash = ?, session_version = ?, otp_expires_at = ?,
                    delivered = false, wrong_codes = ?, sent_at = ?, window_started_at = ?, send_count = ?
                WHERE user_id = ?
                """, tokens.hash(token), hasher.adaptiveLoginHash(user.getId(), token, code), user.getSessionVersion(),
                Timestamp.from(expires), newWindow ? 0 : state.wrongCodes(), Timestamp.from(now),
                Timestamp.from(newWindow ? now : started), newWindow ? 1 : state.sent() + 1, user.getId());
        return new Delivery(user.getId(), user.getEmail(), token, code, now, expires);
    }

    private AppUser lockedUser(String token) {
        UUID id = jdbc.query("SELECT user_id FROM admin_login_adaptive_state WHERE token_hash = ?",
                (rs, index) -> rs.getObject(1, UUID.class), tokens.hash(token)).stream().findFirst()
                .orElseThrow(this::invalid);
        AppUser user = users.findByIdForUpdate(id).orElseThrow(this::invalid);
        if (user.getRole() != UserRole.ADMIN || !user.isActive() || !user.isEmailVerified()
                || user.getOrganization() == null || !user.getOrganization().isActive()) {
            throw invalid();
        }
        return user;
    }

    private State requireChallenge(AppUser user, String token) {
        State state = state(user.getId());
        if (state == null || !tokens.hash(token).equals(state.tokenHash())
                || state.sessionVersion() != user.getSessionVersion()
                || !Instant.now(clock).isBefore(state.sentAt().plus(EmailOtpService.CHALLENGE_TTL))) {
            throw invalid();
        }
        return state;
    }

    private State state(UUID id) {
        return jdbc.query("SELECT * FROM admin_login_adaptive_state WHERE user_id = ?", (rs, index) -> new State(
                rs.getLong("completed_logins"), rs.getInt("failed_logins"), rs.getString("token_hash"),
                rs.getString("code_hash"), rs.getLong("session_version"), instant(rs.getTimestamp("otp_expires_at")),
                rs.getBoolean("delivered"), rs.getInt("wrong_codes"), instant(rs.getTimestamp("sent_at")),
                instant(rs.getTimestamp("window_started_at")), rs.getInt("send_count")), id).stream().findFirst().orElse(null);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private ApplicationException invalid() {
        return new ApplicationException(HttpStatus.BAD_REQUEST, ErrorCode.EMAIL_OTP_INVALID,
                "La solicitud de verificación no es válida. Inicia sesión nuevamente.");
    }

    private record State(long completed, int failures, String tokenHash, String codeHash, long sessionVersion,
                         Instant expires, boolean delivered, int wrongCodes, Instant sentAt, Instant windowStarted,
                         int sent) { }

    public static final class Delivery {
        private final UUID userId;
        private final String email;
        private final String token;
        private final String code;
        private final Instant sentAt;
        private final Instant expires;

        private Delivery(UUID userId, String email, String token, String code, Instant sentAt, Instant expires) {
            this.userId = userId;
            this.email = email;
            this.token = token;
            this.code = code;
            this.sentAt = sentAt;
            this.expires = expires;
        }
    }
}
