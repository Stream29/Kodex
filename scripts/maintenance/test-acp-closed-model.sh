#!/usr/bin/env bash
# Run with bash and PostgreSQL 17 binaries on PATH; no database credentials needed.
set -euo pipefail

here="$(cd -- "$(dirname -- "$0")" && pwd)"
root="$(mktemp -d /tmp/kodex-acp-mig.XXXXXX)"
pg() { env -i PATH="$PATH" LC_ALL=C "$@"; }
cleanup() {
    if [[ -f "$root/data/postmaster.pid" ]] && ! pg pg_ctl -D "$root/data" -m immediate -w stop > /dev/null; then
        printf 'Could not stop the fixture cluster; left at %s\n' "$root" >&2
        return 1
    fi
    rm -rf -- "$root"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

pg initdb -D "$root/data" -U fixture_role -A trust --locale=C --encoding=UTF8 > /dev/null
pg pg_ctl -D "$root/data" -l "$root/postgres.log" \
    -o "-p 5432 -c listen_addresses='' -c unix_socket_directories=$root -c unix_socket_permissions=0700" \
    -w start > /dev/null
conn=(--host="$root" --port=5432 --username=fixture_role --dbname=postgres --no-password)
db() { pg psql -X -q --set=ON_ERROR_STOP=1 "${conn[@]}" "$@"; }
dump() {
    # PostgreSQL's per-dump restore nonce is not part of the schema or data.
    pg pg_dump "${conn[@]}" --schema=acp_fixture "$@" | sed '/^\\restrict /d; /^\\unrestrict /d'
}
reload() {
    db -c 'SET client_min_messages=warning; DROP SCHEMA IF EXISTS acp_fixture CASCADE;'
    db -f "$here/acp-closed-model-fixture.sql"
}
migrate() { db -v acp_schema=acp_fixture -f "$here/acp-closed-model.sql"; }
unchanged_tables=(
    -t 'acp_fixture.acp_sessions_acp_session_id_seq'
    -t 'acp_fixture.acp_session_commits'
    -t 'acp_fixture.acp_submit_commands*'
    -t 'acp_fixture.schedules*'
)
session_projection() {
    db -Atc "SELECT acp_session_id, client_config_id, $1, cwd, title, archived,
        last_config_json, last_usage_json, created_at, updated_at
        FROM acp_fixture.acp_sessions ORDER BY acp_session_id"
}
expect_failure() {
    local message="$1"
    dump > "$root/before.sql"
    if migrate > "$root/error.log" 2>&1; then
        printf 'Unexpected migration success; wanted: %s\n' "$message" >&2
        exit 1
    fi
    grep -F -- "$message" "$root/error.log" >/dev/null || { cat "$root/error.log" >&2; exit 1; }
    dump > "$root/after.sql"
    diff -u "$root/before.sql" "$root/after.sql"
    printf 'Passed rollback/rejection: %s\n' "$message"
}

reload
dump "${unchanged_tables[@]}" > "$root/unchanged-before.sql"
dump --data-only -t acp_fixture.acp_client_configs > "$root/configs-before.sql"
session_projection client_external_session_id > "$root/sessions-before"
migrate
dump "${unchanged_tables[@]}" > "$root/unchanged-after.sql"
diff -u "$root/unchanged-before.sql" "$root/unchanged-after.sql"
dump --data-only -t acp_fixture.acp_client_configs > "$root/configs-after.sql"
diff -u "$root/configs-before.sql" "$root/configs-after.sql"
session_projection external_session_id > "$root/sessions-after"
diff -u "$root/sessions-before" "$root/sessions-after"

db <<'SQL'
SET search_path TO acp_fixture;
DO $$
BEGIN
    IF to_regclass('acp_configs') IS NOT NULL
       OR to_regclass('idx_acp_sessions_env_updated') IS NOT NULL
       OR to_regclass('idx_acp_sessions_updated') IS NULL
       OR to_regclass('idx_acp_client_configs_env') IS NULL
       OR EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = 'acp_sessions'::regclass
           AND NOT attisdropped AND attname IN ('environment_id', 'provider', 'client_launch_json', 'client_external_session_id'))
       OR NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = 'acp_sessions'::regclass
           AND conname = 'acp_sessions_client_config_id_fkey' AND confdeltype = 'r' AND convalidated) THEN
        RAISE EXCEPTION 'Unexpected target schema';
    END IF;
    BEGIN
        INSERT INTO acp_sessions (acp_session_id, external_session_id, cwd, created_at, updated_at)
        VALUES (99, 'new-remote', '/fixture', now(), now());
        RAISE EXCEPTION 'Accepted NULL client_config_id';
    EXCEPTION WHEN not_null_violation THEN NULL;
    END;
    BEGIN
        INSERT INTO acp_sessions (acp_session_id, client_config_id, external_session_id, cwd, created_at, updated_at)
        VALUES (99, 'missing', 'new-remote', '/fixture', now(), now());
        RAISE EXCEPTION 'Accepted unknown configuration';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;
    BEGIN
        INSERT INTO acp_sessions (acp_session_id, client_config_id, external_session_id, cwd, created_at, updated_at)
        VALUES (99, 'alpha', 'shared-remote', '/fixture', now(), now());
        RAISE EXCEPTION 'Accepted repeated remote ID for a client';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    BEGIN
        INSERT INTO acp_sessions (acp_session_id, client_config_id, external_session_id, cwd, created_at, updated_at)
        VALUES (99, 'alpha', ' ', '/fixture', now(), now());
        RAISE EXCEPTION 'Accepted blank remote session ID';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        DELETE FROM acp_client_configs WHERE config_id = 'alpha';
        RAISE EXCEPTION 'Deleted a referenced configuration';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;
END $$;
SQL
printf 'Passed clean conversion and target constraints\n'
expect_failure 'relation "acp_fixture.acp_configs" does not exist'

reject_change() {
    reload
    db -c "SET search_path TO acp_fixture; $1"
    expect_failure "$2"
}
reject_change "UPDATE acp_sessions SET client_config_id = NULL WHERE acp_session_id = 1;" \
    'session 1: missing client binding'
reject_change "DELETE FROM acp_client_configs WHERE config_id = 'alpha';" \
    'session 1: missing referenced client configuration'
reject_change "UPDATE acp_sessions SET client_external_session_id = NULL WHERE acp_session_id = 1;" \
    'session 1: missing real remote session ID'
reject_change "UPDATE acp_client_configs SET environment_id = 'other' WHERE config_id = 'alpha';" \
    'session 1: client environment differs'
reject_change "UPDATE acp_client_configs SET args_json = '[\"a b\",\"--flag\"]' WHERE config_id = 'alpha';" \
    'session 1: client command or arguments differ'
reject_change "UPDATE acp_sessions SET client_launch_json = '{' WHERE acp_session_id = 1;" \
    'session 1: malformed client launch arguments or snapshot'
reject_change "UPDATE acp_sessions SET client_external_session_id = 'shared-remote' WHERE acp_session_id = 3;" \
    'duplicate client/remote session key (includes session 1)'
reject_change "INSERT INTO acp_configs VALUES ('agy', '{\"model\":\"legacy\"}', now());" \
    'legacy provider defaults table is not empty'
# Force a late failure, after columns have been dropped and the IDs rewritten.
reject_change 'CREATE INDEX idx_acp_client_configs_env ON acp_sessions(title);' \
    'relation "idx_acp_client_configs_env" already exists'
