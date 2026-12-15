#!/usr/bin/env bash
# Offline psql entry point: use only an ephemeral socket-only PG 17 cluster.
set -euo pipefail
cd "$(dirname "$0")"
dir="$(mktemp -d /tmp/kodex-v11.XXXXXXXX)"
cleanup() {
    if [[ -e "$dir/db/postmaster.pid" ]]; then pg_ctl -D "$dir/db" -w -m immediate stop >/dev/null; fi
    rm -rf "$dir"
}
trap cleanup EXIT
initdb -D "$dir/db" --no-locale -E UTF8 --no-sync --auth-local=trust --auth-host=reject >/dev/null
pg_ctl -D "$dir/db" -o "-F -k $dir -c listen_addresses=''" -l "$dir/log" -w start >/dev/null
sql() {
    psql -XqAt -P pager=off -h "$dir" -U "$(id -un)" -d postgres -v ON_ERROR_STOP=1 \
        -v target_schema=G2-test "$@"
}
sql <<'SQL'
CREATE ROLE kodex_sql_ro;
CREATE ROLE fixture_app;
CREATE ROLE other_writer;
CREATE ROLE inherited_reader;
GRANT inherited_reader TO kodex_sql_ro;
CREATE SCHEMA "G2-test";
SET search_path TO "G2-test";
\i ../../agent-storage/postgres/src/test/resources/V10ToV11Core.sql
GRANT SELECT, INSERT, UPDATE, DELETE ON agents TO fixture_app;
GRANT SELECT (name) ON sessions TO inherited_reader;
CREATE TABLE cloud_device_tokens(token_id text primary key,token_hash text unique,label text,created_at timestamptz);
INSERT INTO cloud_device_tokens VALUES('device','hash','label',now());
CREATE TABLE cloud_browser_sessions(session_id_hash text primary key, token_id text not null references cloud_device_tokens(token_id), created_at timestamptz,expires_at timestamptz);
INSERT INTO cloud_browser_sessions VALUES('browser','device',now(),now());
CREATE TABLE cloud_providers(id text primary key, label text unique, protocol text, capabilities_json text,
    compaction_strategy_json text, custom_models_json text, base_url text, api_key text, created_at timestamptz, updated_at timestamptz);
INSERT INTO cloud_providers VALUES('ds','fixture','deepseek_responses','["llm"]','{}','[{"id":"v*"}]','https://fixture.invalid','dummy',now(),now());
CREATE TABLE cloud_settings(singleton_key int primary key,backend_json text,frontend_json text,updated_at timestamptz);
INSERT INTO cloud_settings VALUES(1,'{"activeCredentialId":"ds","shell":"abc","newSession":{},"sessionTitle":{"enabled":true},"mcpServers":{"foo":"escaped\u0000text","bar":"literal\\u0000text"}}','{}',now());
SQL
reject() {
    if sql "${@:2}" -f v10-to-v11.sql >"$dir/out" 2>&1 || ! grep -Fq "$1" "$dir/out"; then
        cat "$dir/out" >&2
        exit 1
    fi
}
reject 'Invalid custom model or wildcard' -v app_role=fixture_app
sql <<'SQL'
SET search_path TO "G2-test";
DO $$ BEGIN
    IF (SELECT version FROM schema_version) <> 10 OR to_regclass('cloud_device_auth') IS NOT NULL THEN
        RAISE EXCEPTION 'Failed upgrade did not roll back';
    END IF;
END $$;
UPDATE cloud_providers SET custom_models_json =
    '[{"id":"v3"},{"id":"foo","contextWindowTokens":100},{"id":"v3","effectiveContextWindowPercent":90},{"id":"foo","effectiveContextWindowPercent":45}]';
SQL
reject 'Existing writer does not match app_role'
reject 'Existing writer does not match app_role' -v app_role=other_writer
reject 'Unexpected read-only privileges on sessions' -v app_role=fixture_app
sql <<'SQL'
SET search_path TO "G2-test";
DO $$ BEGIN
    IF (SELECT version FROM schema_version) <> 10 OR to_regclass('cloud_device_auth') IS NOT NULL
       OR NOT has_table_privilege('fixture_app', 'agents', 'UPDATE') THEN
        RAISE EXCEPTION 'Failed ACL check did not roll back';
    END IF;
END $$;
REVOKE SELECT (name) ON sessions FROM inherited_reader;
GRANT other_writer TO fixture_app WITH INHERIT TRUE;
ALTER DEFAULT PRIVILEGES IN SCHEMA "G2-test" GRANT DELETE, TRUNCATE ON TABLES TO fixture_app;
SQL
for privilege in DELETE TRUNCATE; do
    sql -c "ALTER DEFAULT PRIVILEGES IN SCHEMA \"G2-test\" GRANT $privilege ON TABLES TO other_writer"
    reject 'Unexpected DELETE or TRUNCATE on cloud_settings' -v app_role=fixture_app
    sql -c "ALTER DEFAULT PRIVILEGES IN SCHEMA \"G2-test\" REVOKE $privilege ON TABLES FROM other_writer"
done
sql -v app_role=fixture_app -f v10-to-v11.sql
reject 'Expected PostgreSQL schema_version = 10, found 11'
sql <<'SQL'
SET search_path TO "G2-test";
DO $$ BEGIN
    IF NOT EXISTS (SELECT FROM cloud_device_tokens JOIN cloud_browser_sessions USING (token_id)
                   WHERE role = 'FrontendClient' AND auth_method = 'device_token')
       OR NOT EXISTS (SELECT FROM cloud_providers WHERE protocol = 'deepseek_responses'
                      AND extra_models_json::jsonb = '["v3","foo"]'
                      AND model_overrides_json::jsonb = '[{"pattern":"foo","contextWindow":100,"effectiveContextWindowPercent":45},{"pattern":"v3","effectiveContextWindowPercent":90}]')
       OR NOT EXISTS (SELECT FROM cloud_settings WHERE revision = 1
                      AND replace(backend_json, '\u0000', '\u0001')::jsonb #>> '{newSession,providerConfig,providerId}' = 'ds'
                      AND strpos(backend_json, 'escaped\u0000text') > 0
                      AND strpos(backend_json, 'literal\\u0000text') > 0)
       OR has_any_column_privilege('kodex_sql_ro', 'cloud_providers', 'SELECT')
       OR NOT has_table_privilege('fixture_app', 'cloud_device_auth', 'INSERT') THEN
        RAISE EXCEPTION 'Incorrect data or privileges after migration';
    END IF;
END $$;
-- Exercise the actual non-owner with both v10 objects and rebuilt v11 tables.
SET ROLE fixture_app;
SELECT version FROM schema_version;
SELECT * FROM session_catalog_view LIMIT 0;
SELECT * FROM agent_timeline_preview_view LIMIT 0;
SELECT nextval('terminal_ref_seq');
SELECT nextval('agents_agent_id_seq');
SELECT backend_instance_id FROM cloud_backend_metadata;
DO $$ BEGIN
    INSERT INTO cloud_settings (singleton_key, backend_json, frontend_json, updated_at)
    VALUES (1, '{}', '{}', now()) ON CONFLICT (singleton_key) DO NOTHING;
    UPDATE cloud_settings SET revision = revision + 1 WHERE singleton_key = 1 AND revision = 1;
    BEGIN
        DELETE FROM cloud_settings;
        RAISE EXCEPTION 'Application could delete the settings singleton';
    EXCEPTION WHEN insufficient_privilege THEN NULL;
    END;
    BEGIN
        TRUNCATE cloud_settings;
        RAISE EXCEPTION 'Application could truncate cloud_settings';
    EXCEPTION WHEN insufficient_privilege THEN NULL;
    END;
    IF (SELECT revision FROM cloud_settings WHERE singleton_key = 1) IS DISTINCT FROM 2 THEN
        RAISE EXCEPTION 'Application settings update did not survive';
    END IF;
END $$;
INSERT INTO cloud_passkey_challenges VALUES ('fixture', 'login', '{}', now());
UPDATE cloud_passkey_challenges SET payload_json = '{}' WHERE challenge = 'fixture';
DELETE FROM cloud_passkey_challenges WHERE challenge = 'fixture';
RESET ROLE;

CREATE SCHEMA "G2-owner";
SET search_path TO "G2-owner";
\i ../../agent-storage/postgres/src/test/resources/V10ToV11Core.sql
ALTER DEFAULT PRIVILEGES IN SCHEMA "G2-owner" GRANT SELECT ON TABLES TO PUBLIC;
SQL
sql -v target_schema=G2-owner -v read_only_role= -f v10-to-v11.sql
sql <<'SQL'
SET search_path TO "G2-owner";
DO $$ BEGIN
    IF (SELECT version FROM schema_version) <> 11
       OR has_any_column_privilege('public', 'cloud_providers', 'SELECT')
       OR has_table_privilege('kodex_sql_ro', 'agents', 'SELECT') THEN
        RAISE EXCEPTION 'Invalid owner-only migration without an Agent SQL role';
    END IF;
END $$;
SQL
