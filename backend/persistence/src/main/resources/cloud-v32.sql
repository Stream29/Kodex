-- Shared by fresh initialization and the offline v31 -> v32 migration.
-- Caller owns the transaction and sets search_path to <target_schema>, pg_catalog, pg_temp.

DO $v32_pre$
DECLARE
    ns oid := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    default_coll oid := (
        SELECT oid FROM pg_catalog.pg_collation
        WHERE collnamespace = 'pg_catalog'::regnamespace AND collname = 'default'
    );
BEGIN
    IF pg_catalog.current_setting('standard_conforming_strings') <> 'on' THEN
        RAISE EXCEPTION 'cloud-v32.sql requires standard_conforming_strings = on';
    END IF;
    IF ns IS NULL OR default_coll IS NULL THEN
        RAISE EXCEPTION 'Missing target schema or pg_catalog."default" collation';
    END IF;
    IF (
        SELECT count(*) FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        WHERE c.relnamespace = ns AND c.relkind = 'r' AND NOT a.attisdropped
          AND (
              (c.relname = 'users' AND a.attname = 'user_id' AND a.attnotnull)
              OR (c.relname = 'tenant_invitations' AND a.attname = 'invite_id' AND a.attnotnull)
          )
          AND a.atttypid = 'pg_catalog.text'::pg_catalog.regtype
          AND a.attcollation = default_coll
    ) <> 2 OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        WHERE c.relnamespace = ns AND c.relname = 'users' AND c.relkind = 'r'
          AND a.attname = 'email' AND NOT a.attisdropped AND NOT a.attnotnull
          AND a.atttypid = 'pg_catalog.text'::pg_catalog.regtype
    ) THEN
        RAISE EXCEPTION 'Expected v31 users(user_id, email) and tenant_invitations(invite_id) columns before cloud-v32.sql';
    END IF;
    IF EXISTS (
        SELECT FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        WHERE c.relnamespace = ns AND c.relname = 'users'
          AND a.attname = 'email_verified_at' AND NOT a.attisdropped
    ) OR EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = ns AND c.relname = 'users'
          AND k.conname = 'users_email_verified_at_check'
    ) OR EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ns
          AND c.relname IN (
              'email_challenges', 'email_send_limits',
              'idx_email_challenges_expires_at', 'idx_email_send_limits_window_start'
          )
    ) THEN
        RAISE EXCEPTION 'Pre-existing v32 email verification objects found before cloud-v32.sql';
    END IF;
END $v32_pre$;

ALTER TABLE users
    ADD COLUMN email_verified_at TIMESTAMPTZ,
    ADD CONSTRAINT users_email_verified_at_check CHECK (
        email_verified_at IS NULL OR email IS NOT NULL
    );

CREATE TABLE email_challenges (
    invite_id TEXT,
    user_id TEXT,
    target_digest BYTEA NOT NULL,
    generation_salt BYTEA NOT NULL,
    code_mac BYTEA NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    attempts_left INTEGER NOT NULL,
    CONSTRAINT email_challenges_invite_id_key UNIQUE (invite_id),
    CONSTRAINT email_challenges_user_id_key UNIQUE (user_id),
    CONSTRAINT email_challenges_invite_id_fkey
        FOREIGN KEY (invite_id) REFERENCES tenant_invitations(invite_id) ON DELETE CASCADE,
    CONSTRAINT email_challenges_user_id_fkey
        FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE,
    CONSTRAINT email_challenges_subject_check CHECK (
        (invite_id IS NOT NULL) <> (user_id IS NOT NULL)
    ),
    CONSTRAINT email_challenges_target_digest_check CHECK (
        pg_catalog.octet_length(target_digest) = 32
    ),
    CONSTRAINT email_challenges_generation_salt_check CHECK (
        pg_catalog.octet_length(generation_salt) = 16
    ),
    CONSTRAINT email_challenges_code_mac_check CHECK (
        pg_catalog.octet_length(code_mac) = 32
    ),
    CONSTRAINT email_challenges_attempts_left_check CHECK (
        attempts_left BETWEEN 1 AND 5
    )
);

CREATE INDEX idx_email_challenges_expires_at ON email_challenges (expires_at);

CREATE TABLE email_send_limits (
    dimension TEXT NOT NULL,
    key_digest BYTEA NOT NULL,
    window_start TIMESTAMPTZ NOT NULL,
    send_count INTEGER NOT NULL,
    last_sent_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT email_send_limits_pkey PRIMARY KEY (dimension, key_digest),
    CONSTRAINT email_send_limits_dimension_check CHECK (
        dimension IN ('email', 'invite', 'user')
    ),
    CONSTRAINT email_send_limits_key_digest_check CHECK (
        pg_catalog.octet_length(key_digest) = 32
    ),
    CONSTRAINT email_send_limits_send_count_check CHECK (
        send_count BETWEEN 1 AND 5
    )
);

CREATE INDEX idx_email_send_limits_window_start ON email_send_limits (window_start, last_sent_at);

REVOKE ALL PRIVILEGES ON TABLE email_challenges, email_send_limits FROM PUBLIC;

DO $v32_revoke_reader$
BEGIN
    IF pg_catalog.to_regrole('kodex_sql_ro') IS NOT NULL THEN
        EXECUTE pg_catalog.format(
            'REVOKE ALL PRIVILEGES ON TABLE %I.email_challenges, %I.email_send_limits FROM kodex_sql_ro',
            pg_catalog.current_schema(), pg_catalog.current_schema()
        );
    END IF;
END $v32_revoke_reader$;
