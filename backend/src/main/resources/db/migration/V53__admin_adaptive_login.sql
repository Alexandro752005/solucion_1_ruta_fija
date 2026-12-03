CREATE TABLE admin_login_adaptive_state (
    user_id UUID PRIMARY KEY REFERENCES app_user(id) ON DELETE CASCADE,
    completed_logins BIGINT NOT NULL DEFAULT 0 CHECK (completed_logins >= 0),
    failed_logins SMALLINT NOT NULL DEFAULT 0 CHECK (failed_logins BETWEEN 0 AND 5),
    token_hash VARCHAR(64) UNIQUE,
    code_hash VARCHAR(64),
    session_version BIGINT,
    otp_expires_at TIMESTAMPTZ,
    delivered BOOLEAN NOT NULL DEFAULT FALSE,
    wrong_codes SMALLINT NOT NULL DEFAULT 0 CHECK (wrong_codes BETWEEN 0 AND 5),
    sent_at TIMESTAMPTZ,
    window_started_at TIMESTAMPTZ,
    send_count SMALLINT NOT NULL DEFAULT 0 CHECK (send_count BETWEEN 0 AND 3),
    CHECK (NOT delivered OR token_hash IS NOT NULL),
    CHECK ((token_hash IS NULL AND code_hash IS NULL AND session_version IS NULL AND otp_expires_at IS NULL)
        OR (token_hash IS NOT NULL AND code_hash IS NOT NULL AND session_version IS NOT NULL AND otp_expires_at IS NOT NULL)),
    CHECK ((send_count = 0 AND window_started_at IS NULL AND sent_at IS NULL)
        OR (send_count > 0 AND window_started_at IS NOT NULL AND sent_at IS NOT NULL))
);

DO $$
DECLARE
    account_role NAME;
BEGIN
    FOREACH account_role IN ARRAY ARRAY['rf_app', 'rf_test', 'rf_g3_runtime'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = account_role) THEN
            EXECUTE format('GRANT SELECT, INSERT, UPDATE ON public.admin_login_adaptive_state TO %I', account_role);
        END IF;
    END LOOP;
END
$$;
