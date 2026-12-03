CREATE SEQUENCE password_recovery_request_order;

CREATE TABLE password_recovery_challenge (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    request_order BIGINT NOT NULL UNIQUE,
    identity_key VARCHAR(64) NOT NULL,
    platform VARCHAR(6) NOT NULL CHECK (platform IN ('CRM', 'MOBILE')),
    session_version BIGINT NOT NULL,
    email_verified_at TIMESTAMPTZ NOT NULL,
    otp_hash VARCHAR(64),
    otp_expires_at TIMESTAMPTZ NOT NULL,
    delivered BOOLEAN NOT NULL DEFAULT FALSE,
    reset_token_hash VARCHAR(64),
    reset_expires_at TIMESTAMPTZ,
    CHECK ((otp_hash IS NOT NULL AND reset_token_hash IS NULL AND reset_expires_at IS NULL)
        OR (otp_hash IS NULL AND reset_token_hash IS NOT NULL AND reset_expires_at IS NOT NULL AND delivered))
);

CREATE INDEX ix_password_recovery_user ON password_recovery_challenge (user_id, request_order);
CREATE INDEX ix_password_recovery_expiry
    ON password_recovery_challenge (COALESCE(reset_expires_at, otp_expires_at));

CREATE TABLE password_recovery_limit (
    scope VARCHAR(24) NOT NULL,
    scope_key VARCHAR(64) NOT NULL,
    attempts INTEGER NOT NULL CHECK (attempts > 0),
    window_expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (scope, scope_key)
);

CREATE INDEX ix_password_recovery_limit_expiry ON password_recovery_limit (window_expires_at);

DO $$
DECLARE
    account_role NAME;
BEGIN
    FOREACH account_role IN ARRAY ARRAY['rf_app','rf_test'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = account_role) THEN
            EXECUTE format(
                'GRANT SELECT, INSERT, UPDATE, DELETE ON public.password_recovery_challenge, public.password_recovery_limit TO %I',
                account_role
            );
            EXECUTE format('GRANT USAGE ON SEQUENCE public.password_recovery_request_order TO %I', account_role);
        END IF;
    END LOOP;
END
$$;
