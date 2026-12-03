package pe.rutafija.identity.infrastructure;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PasswordRecoveryStore {
    private static final RowMapper<Challenge> CHALLENGE = (rs, row) -> {
        Timestamp resetExpiry = rs.getTimestamp("reset_expires_at");
        return new Challenge(
                rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getLong("request_order"),
                rs.getString("identity_key"),
                rs.getString("platform"),
                rs.getLong("session_version"),
                rs.getTimestamp("email_verified_at").toInstant(),
                rs.getString("otp_hash"),
                rs.getTimestamp("otp_expires_at").toInstant(),
                rs.getBoolean("delivered"),
                rs.getString("reset_token_hash"),
                resetExpiry == null ? null : resetExpiry.toInstant()
        );
    };

    private final JdbcTemplate jdbc;

    public PasswordRecoveryStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public int consume(String scope, String key, int bound, Duration window, Instant now) {
        return consume(scope, key, bound, window, now, false, false);
    }

    public int reserveSend(String identityKey, int bound, Duration window, Instant now) {
        // Refresh the identity window on every accepted reservation to deny boundary bursts.
        return consume("send-identity", identityKey, bound, window, now, true, false);
    }

    public void recordFailure(String scope, String key, int bound, Duration window, Instant now) {
        consume(scope, key, bound, window, now, false, true);
    }

    private int consume(String scope, String key, int bound, Duration window, Instant now,
                        boolean extendOnSuccess, boolean extendOnLimit) {
        Timestamp current = Timestamp.from(now);
        return jdbc.query("""
                INSERT INTO password_recovery_limit AS limiter (scope, scope_key, attempts, window_expires_at)
                VALUES (?, ?, 1, ?)
                ON CONFLICT (scope, scope_key) DO UPDATE SET
                    attempts = CASE WHEN limiter.window_expires_at <= ? THEN 1 ELSE limiter.attempts + 1 END,
                    window_expires_at = CASE
                        WHEN limiter.window_expires_at <= ? THEN EXCLUDED.window_expires_at
                        WHEN ? OR (? AND limiter.attempts = ?)
                            THEN GREATEST(limiter.window_expires_at, EXCLUDED.window_expires_at)
                        ELSE limiter.window_expires_at
                    END
                WHERE limiter.window_expires_at <= ? OR limiter.attempts < ?
                RETURNING attempts
                """, (rs, row) -> rs.getInt(1), scope, key, Timestamp.from(now.plus(window)),
                current, current, extendOnSuccess, extendOnLimit, bound - 1, current, bound).stream().findFirst().orElse(0);
    }

    public boolean exhausted(String scope, String key, int bound, Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM password_recovery_limit
                    WHERE scope = ? AND scope_key = ? AND attempts >= ? AND window_expires_at > ?
                )
                """, Boolean.class, scope, key, bound, Timestamp.from(now)));
    }

    public long nextRequestOrder() {
        return jdbc.queryForObject("SELECT nextval('password_recovery_request_order')", Long.class);
    }

    public boolean hasNewerDelivery(UUID userId, long requestOrder) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM password_recovery_challenge
                    WHERE user_id = ? AND request_order > ? AND delivered
                )
                """, Boolean.class, userId, requestOrder));
    }

    public void insert(Challenge challenge) {
        jdbc.update("""
                INSERT INTO password_recovery_challenge
                    (id, user_id, request_order, identity_key, platform, session_version, email_verified_at, otp_hash, otp_expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, challenge.id(), challenge.userId(), challenge.requestOrder(), challenge.identityKey(), challenge.platform(),
                challenge.sessionVersion(), Timestamp.from(challenge.emailVerifiedAt()), challenge.otpHash(),
                Timestamp.from(challenge.otpExpiresAt()));
    }

    public Optional<ChallengeOwner> findOwner(UUID challengeId) {
        return jdbc.query("""
                SELECT user_id, identity_key FROM password_recovery_challenge WHERE id = ?
                """, (rs, row) -> new ChallengeOwner(rs.getObject(1, UUID.class), rs.getString(2)), challengeId)
                .stream().findFirst();
    }

    public Optional<Challenge> lock(UUID challengeId) {
        return jdbc.query("""
                SELECT * FROM password_recovery_challenge WHERE id = ? FOR UPDATE
                """, CHALLENGE, challengeId).stream().findFirst();
    }

    public void activateAndSupersede(Challenge challenge) {
        jdbc.update("UPDATE password_recovery_challenge SET delivered = TRUE WHERE id = ?", challenge.id());
        jdbc.update("""
                DELETE FROM password_recovery_challenge
                WHERE user_id = ? AND request_order < ? AND otp_hash IS NOT NULL
                """, challenge.userId(), challenge.requestOrder());
    }

    public void replaceOtpWithGrant(UUID challengeId, String grantHash, Instant expiresAt) {
        jdbc.update("""
                UPDATE password_recovery_challenge
                SET otp_hash = NULL, reset_token_hash = ?, reset_expires_at = ?
                WHERE id = ?
                """, grantHash, Timestamp.from(expiresAt), challengeId);
    }

    public void delete(UUID challengeId) {
        jdbc.update("DELETE FROM password_recovery_challenge WHERE id = ?", challengeId);
    }

    public void purgeExpired(Instant now) {
        Timestamp cutoff = Timestamp.from(now);
        jdbc.update("DELETE FROM password_recovery_challenge WHERE COALESCE(reset_expires_at, otp_expires_at) <= ?",
                cutoff);
        jdbc.update("DELETE FROM password_recovery_limit WHERE window_expires_at <= ?", cutoff);
    }

    public record ChallengeOwner(UUID userId, String identityKey) { }

    public record Challenge(UUID id, UUID userId, long requestOrder, String identityKey, String platform, long sessionVersion,
                            Instant emailVerifiedAt, String otpHash, Instant otpExpiresAt, boolean delivered,
                            String resetTokenHash, Instant resetExpiresAt) { }
}
