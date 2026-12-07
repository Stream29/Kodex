#!/usr/bin/env bash
# Run with Bash and PostgreSQL 17 (with LZ4) on PATH. No credentials needed.
set -euo pipefail

here="$(cd -- "$(dirname -- "$0")" && pwd)"
repo="$(cd -- "$here/../.." && pwd)"
schema='unify fixture'
fail() { printf '%s\n' "$*" >&2; exit 1; }
pg() { env -i PATH="$PATH" LC_ALL=C "$@"; }

[[ "$(pg initdb --version)" == "initdb (PostgreSQL) 17."* ]] || fail 'PostgreSQL 17 initdb is required'
root="$(mktemp -d /tmp/kodex-unify-mig.XXXXXX)"
port=$((16384 + RANDOM))
cleanup() {
    if [[ -f "$root/data/postmaster.pid" ]] && ! pg pg_ctl -D "$root/data" -m immediate -w stop >/dev/null; then
        printf 'Could not stop the fixture cluster; left at %s\n' "$root" >&2
        exit 1
    fi
    rm -rf -- "$root" || exit 1
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

pg initdb -D "$root/data" -U fixture_role -A trust --locale=C --encoding=UTF8 >/dev/null
if ! pg pg_ctl -D "$root/data" -l "$root/postgres.log" \
    -o "-p $port -c listen_addresses='' -c unix_socket_directories=$root -c unix_socket_permissions=0700 -c timezone=UTC" \
    -w start >/dev/null; then
    cat "$root/postgres.log" >&2
    exit 1
fi

conn=(--host="$root" --port="$port" --username=fixture_role --no-password)
db() { pg psql -X -q --set=ON_ERROR_STOP=1 "${conn[@]}" --dbname=postgres "$@"; }
dump() {
    # The randomly generated restore nonce is not part of the schema or data.
    pg pg_dump "${conn[@]}" --schema="\"$schema\"" "$@" | sed '/^\\restrict /d; /^\\unrestrict /d'
}
reload() {
    db -c 'SET client_min_messages = warning; DROP SCHEMA IF EXISTS "unify fixture" CASCADE;'
    db -f "$here/unify-sessions-table-fixture.sql"
}
legacy_sql() { db -c "SET search_path TO \"$schema\"; $1"; }
run_sql() { db -f "$here/unify-sessions-table.sql" "$@"; }
migrate() { run_sql -v "target_schema=$schema" >"$root/migration.out"; }

require_diagnostic() {
    grep -F -- "$1" "$root/error.log" >/dev/null || { cat "$root/error.log" >&2; fail "Missing diagnostic: $1"; }
}
expect_failure() {
    local message="$1"
    shift
    dump --dbname=postgres >"$root/before.sql"
    if "$@" >"$root/error.log" 2>&1; then
        fail "Unexpected migration success; wanted: $message"
    fi
    require_diagnostic "$message"
    dump --dbname=postgres >"$root/after.sql"
    diff -u "$root/before.sql" "$root/after.sql"
    printf 'Passed rejection and rollback: %s\n' "$message"
}
reject_change() {
    reload
    legacy_sql "$1"
    expect_failure "$2" migrate
}

snapshot() {
    local archive="$1" acp_projection="$2" schedules="$3"
    # Compare exact contents by stable domain IDs, not the new internal Session IDs.
    db -At <<SQL
SET search_path TO "$schema";
SELECT row_to_json(v) FROM session_catalog_view v ORDER BY root_agent_id;
SELECT row_to_json(s) FROM ($acp_projection) s ORDER BY acp_session_id;
SELECT row_to_json(a) FROM (
    SELECT agent_id, root_agent_id, parent_agent_id, cache_nonce,
           CASE WHEN parent_agent_id IS NOT NULL THEN completed END AS child_completed
    FROM agents
) a ORDER BY agent_id;
SELECT row_to_json(a) FROM ($archive) a ORDER BY root_agent_id;
SELECT row_to_json(s) FROM ($schedules) s ORDER BY schedule_id;
SELECT row_to_json(t) FROM agent_commits t ORDER BY agent_id, commit_index, type;
SELECT row_to_json(t) FROM agent_await_deadlines t ORDER BY agent_id;
SELECT row_to_json(t) FROM acp_client_configs t ORDER BY config_id;
SELECT row_to_json(t) FROM acp_session_commits t ORDER BY acp_session_id, commit_index;
SELECT row_to_json(t) FROM acp_submit_commands t ORDER BY admission_order;
SELECT last_value, is_called FROM agents_agent_id_seq;
SELECT last_value, is_called FROM schedules_schedule_id_seq;
SELECT last_value, is_called FROM acp_submit_commands_admission_order_seq;
SQL
}
acp_projection='SELECT acp_session_id, client_config_id, external_session_id, cwd, title, archived,
    last_config_json, last_usage_json, created_at, updated_at FROM acp_sessions'
schedule_metadata='sch.schedule_id, sch.trigger_at, sch.cron, sch.description, sch.created_at'

reload
# Exercise revocation of stale public grants on the two retained core tables.
legacy_sql 'GRANT ALL PRIVILEGES ON schedules, agent_await_deadlines TO PUBLIC;'
snapshot 'SELECT agent_id AS root_agent_id, completed AS archived FROM agents WHERE parent_agent_id IS NULL' \
    "$acp_projection" \
    "SELECT $schedule_metadata, sch.target_type, sch.agent_id, sch.acp_session_id FROM schedules sch" >"$root/rows-before"
migrate
snapshot "SELECT root_agent_id, archived FROM sessions WHERE kind = 'built_in'" \
    "$acp_projection" \
    "SELECT $schedule_metadata, CASE WHEN s.kind = 'built_in' THEN 'agent' ELSE 'acp_session' END AS target_type,
        s.root_agent_id AS agent_id, s.acp_session_id FROM schedules sch JOIN sessions s USING (session_id)" >"$root/rows-after"
diff -u "$root/rows-before" "$root/rows-after"
printf 'Passed full data and identity-sequence comparison\n'

# Build the comparison schema from the actual Kotlin DDL, not a second copy of
# the migration. These lists currently contain only SQL string literals, plus
# the two commit-type interpolations. Reject unknown list entries.
emit_ddl() {
    awk -v start="$1" -v types="$2" '
        !inside && index($0, start) { inside = 1; next }
        !inside { next }
        multi && /^[[:space:]]*"""\.trimIndent\(\),[[:space:]]*$/ { multi = 0; print ";"; next }
        multi { gsub(/\$(CommitTypes|CommitTypeCheckValues)/, types); print; next }
        /^[[:space:]]*"""[[:space:]]*$/ { multi = 1; next }
        /^[[:space:]]*"[^"]*",$/ {
            sub(/^[[:space:]]*"/, ""); sub(/",$/, ";"); print; next
        }
        /^[[:space:]]*(\/\/.*)?$/ { next }
        /^[[:space:]]*\)( \+ AcpSubmitSchema)?$/ { done = 1; exit }
        { print "Unrecognized Kotlin DDL entry: " $0 > "/dev/stderr"; exit 1 }
        END { if (!done) exit 1 }
    ' "$3"
}
wire_names() {
    sed -nE "/enum class $1[(]/,/public companion object/ s/^[[:space:]]+[[:alnum:]_]+\\(\"([a-z0-9_]+)\",.*/'\\1'/p" "$2" | paste -sd, -
}
core_pkg="$repo/agent-storage/postgres/src/main/kotlin/io/github/stream29/kodex/agentstorage/postgres"
agent_model="$repo/agent-storage/clean-models/src/specMain/kotlin/io/github/stream29/kodex/agentstorage/cleanmodels/stable"
acp_pkg="$repo/acp/backend/src/main/kotlin/io/github/stream29/kodex/acp/backend"
acp_model="$repo/acp/contract/src/specMain/kotlin/io/github/stream29/kodex/acp/contract"
agent_types="$(wire_names AgentCommitType "$agent_model/AgentCommit.kt")"
acp_types="$(wire_names AcpCommitType "$acp_model/AcpCommits.kt")"
[[ -n "$agent_types" && -n "$acp_types" ]] || fail 'Could not read Kotlin commit types'
{
    printf 'CREATE SCHEMA "%s";\nSET search_path TO "%s";\n' "$schema" "$schema"
    emit_ddl 'private val CoreDdl = listOf(' "$agent_types" "$core_pkg/PostgresSchema.kt"
    emit_ddl 'public val Statements: List<String> = listOf(' "$acp_types" "$acp_pkg/AcpPersistence.kt"
    emit_ddl 'internal val AcpSubmitSchema = listOf(' '' "$acp_pkg/AcpSubmitLedger.kt"
} >"$root/fresh.sql"
db -c 'CREATE DATABASE fresh_schema'
db --dbname=fresh_schema -f "$root/fresh.sql"

schema_dump() {
    # ALTER TABLE appends schedules.session_id. Compare its definition, not
    # its physical ordinal; the startup gate compares table columns as a set.
    dump --schema-only "$@" | awk '
        /^CREATE TABLE "unify fixture"\.schedules \($/ { print; schedule = 1; next }
        schedule && /^\);$/ {
            if (!field) exit 1
            print field; print
            schedule = 0; next
        }
        schedule {
            sub(/,$/, "")
            if ($0 ~ /^    session_id /) field = $0
            else print $0 ","
            next
        }
        { print }
        END { if (!field || schedule) exit 1 }
    '
}
schema_dump --dbname=fresh_schema >"$root/fresh.dump"
schema_dump --dbname=postgres >"$root/migrated.dump"
diff -u "$root/fresh.dump" "$root/migrated.dump"
printf 'Passed schema equivalence to fresh Kotlin DDL\n'

expect_failure 'already migrated or partial target schema' migrate

db <<'SQL'
SET search_path TO "unify fixture";
CREATE ROLE fixture_agent_reader;
CREATE ROLE fixture_acp_reader;
GRANT USAGE ON SCHEMA "unify fixture" TO fixture_agent_reader, fixture_acp_reader;
GRANT SELECT ON session_catalog_view TO fixture_agent_reader;
GRANT SELECT ON acp_sessions TO fixture_acp_reader;

SET ROLE fixture_agent_reader;
DO $$
BEGIN
    IF (SELECT count(*) FROM session_catalog_view) <> 2 THEN
        RAISE EXCEPTION 'Unexpected built-in rows for the Agent SQL reader';
    END IF;
END $$;
SET ROLE fixture_acp_reader;
DO $$
BEGIN
    IF (SELECT count(*) FROM acp_sessions) <> 2 THEN
        RAISE EXCEPTION 'Unexpected ACP rows for the ACP SQL reader';
    END IF;
END $$;
RESET ROLE;

CREATE FUNCTION pg_temp.expect_error(command text, expected text, expected_constraint text DEFAULT NULL)
RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    constraint_hit text;
BEGIN
    EXECUTE command;
    RAISE EXCEPTION 'Unexpected success: %', command;
EXCEPTION WHEN OTHERS THEN
    GET STACKED DIAGNOSTICS constraint_hit = CONSTRAINT_NAME;
    IF SQLSTATE <> expected OR (expected_constraint IS NOT NULL AND constraint_hit <> expected_constraint) THEN
        RAISE;
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (SELECT FROM agents WHERE parent_agent_id IS NULL AND completed)
       OR NOT EXISTS (SELECT FROM sessions WHERE acp_session_id = 4 AND name IS NULL AND environment_id IS NULL)
       OR nextval('acp_session_id_seq') <> 5 THEN
        RAISE EXCEPTION 'Bad root completion reset, ACP name normalization, or next ACP ID';
    END IF;
    IF EXISTS (
        SELECT FROM unnest(ARRAY['sessions', 'schedules', 'agent_await_deadlines', 'acp_session_runtime']) AS t(name)
        WHERE has_table_privilege('fixture_agent_reader', t.name,
                                  'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN')
           OR has_table_privilege('fixture_acp_reader', t.name,
                                  'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN')
    ) OR has_table_privilege('fixture_agent_reader', 'acp_sessions', 'SELECT')
      OR has_table_privilege('fixture_acp_reader', 'session_catalog_view', 'SELECT') THEN
        RAISE EXCEPTION 'Private tables or cross-kind views are accessible to SQL readers';
    END IF;

    PERFORM pg_temp.expect_error(
        'INSERT INTO sessions (kind, root_agent_id, environment_id) VALUES (''built_in'', 2, ''fixture-local'')',
        '23503', 'sessions_built_in_root_fk');
    PERFORM pg_temp.expect_error('UPDATE agents SET completed = TRUE WHERE agent_id = 4',
                                '23514', 'agents_root_not_completed_check');
    PERFORM pg_temp.expect_error('DELETE FROM acp_client_configs WHERE config_id = ''alpha''',
                                '23503', 'sessions_client_config_id_fkey');
    PERFORM pg_temp.expect_error(
        'INSERT INTO schedules (session_id, description, created_at) VALUES (-1, ''invalid'', now())',
        '23503', 'schedules_session_id_fkey');
    PERFORM pg_temp.expect_error(
        'UPDATE acp_session_runtime SET client_config_id = ''alpha'', external_session_id = ''different'' WHERE acp_session_id = 4',
        '23503', 'acp_session_runtime_session_fk');
    PERFORM pg_temp.expect_error(
        'INSERT INTO acp_session_commits VALUES (1, 9, ''user_message'', now(), ''{}'', ''receipt-3'')',
        '23505', 'idx_acp_commits_schedule_receipt');
    PERFORM pg_temp.expect_error('UPDATE session_catalog_view SET name = ''bad''', '55000');
    PERFORM pg_temp.expect_error('UPDATE acp_sessions SET cwd = ''/bad''', '55000');

    DELETE FROM agents WHERE agent_id = 1;
    IF (SELECT array_agg(schedule_id ORDER BY schedule_id) FROM schedules) IS DISTINCT FROM ARRAY[3,4,5,6]::bigint[] THEN
        RAISE EXCEPTION 'Built-in cascade did not delete exactly its schedules';
    END IF;
    DELETE FROM sessions WHERE acp_session_id = 1;
    IF (SELECT array_agg(schedule_id ORDER BY schedule_id) FROM schedules) IS DISTINCT FROM ARRAY[5,6]::bigint[]
       OR EXISTS (SELECT FROM acp_session_runtime WHERE acp_session_id = 1)
       OR EXISTS (SELECT FROM acp_session_commits WHERE acp_session_id = 1)
       OR EXISTS (SELECT FROM acp_submit_commands WHERE acp_session_id = 1)
       OR NOT EXISTS (SELECT FROM acp_session_runtime WHERE acp_session_id = 4)
       OR NOT EXISTS (SELECT FROM acp_session_commits WHERE acp_session_id = 4)
       OR NOT EXISTS (SELECT FROM acp_submit_commands WHERE acp_session_id = 4) THEN
        RAISE EXCEPTION 'ACP cascade did not delete exactly its schedules, runtime, history, and queued commands';
    END IF;
END $$;
SQL
printf 'Passed target constraints, read-only views, grants, and cascades\n'

reload
expect_failure 'Pass -v target_schema=' run_sql
expect_failure 'target_schema must name an existing, accessible schema' run_sql -v target_schema=does_not_exist
expect_failure 'target_schema must name an existing, accessible schema' run_sql -v target_schema=
expect_failure 'missing legacy table agents' run_sql -v target_schema=public
reject_change 'ALTER TABLE session_catalog_view RENAME TO legacy_catalog;
    CREATE VIEW session_catalog_view AS SELECT * FROM legacy_catalog;' \
    'already migrated or partial target schema'
reject_change 'ALTER TABLE acp_sessions RENAME TO legacy_acp;
    CREATE VIEW acp_sessions AS SELECT * FROM legacy_acp;' \
    'already migrated or partial target schema'
reject_change 'ALTER TABLE acp_sessions DROP CONSTRAINT acp_sessions_client_config_id_fkey;' \
    'expected the closed ACP model'
reject_change 'DELETE FROM session_catalog_view WHERE root_agent_id = 1;' \
    'root agent 1 must have exactly one catalog row'
reject_change 'ALTER TABLE session_catalog_view DROP CONSTRAINT session_catalog_view_pkey;
    INSERT INTO session_catalog_view SELECT * FROM session_catalog_view WHERE root_agent_id = 1;' \
    'root agent 1 must have exactly one catalog row'
reject_change "INSERT INTO session_catalog_view (root_agent_id, environment_id) VALUES (2, 'fixture-local');" \
    'catalog row 2 points to a child or missing agent'
reject_change "SET session_replication_role = replica;
    INSERT INTO session_catalog_view (root_agent_id, environment_id) VALUES (99, 'fixture-local');" \
    'catalog row 99 points to a child or missing agent'
reject_change 'ALTER TABLE acp_sessions ALTER COLUMN client_config_id DROP NOT NULL;
    UPDATE acp_sessions SET client_config_id = NULL WHERE acp_session_id = 1;' \
    'ACP session 1 has a blank or missing client configuration'
reject_change "INSERT INTO acp_client_configs (config_id, name, environment_id, command, updated_at)
    VALUES ('', 'Empty binding', 'fixture-local', '/opt/ACP Client', now());
    UPDATE acp_sessions SET client_config_id = '' WHERE acp_session_id = 1;" \
    'ACP session 1 has a blank or missing client configuration'
reject_change "SET session_replication_role = replica; DELETE FROM acp_client_configs WHERE config_id = 'alpha';" \
    'ACP session 1 has a blank or missing client configuration'
reject_change "ALTER TABLE acp_sessions DROP CONSTRAINT acp_sessions_external_session_id_check;
    UPDATE acp_sessions SET external_session_id = E' \\t' WHERE acp_session_id = 1;" \
    'ACP session 1 has a blank remote session ID'
reject_change "ALTER TABLE acp_sessions DROP CONSTRAINT acp_sessions_client_config_id_external_session_id_key,
    ADD CONSTRAINT acp_sessions_client_config_id_external_session_id_key UNIQUE (client_config_id, external_session_id, acp_session_id);
    UPDATE acp_sessions SET client_config_id = 'alpha' WHERE acp_session_id = 4;" \
    'duplicate ACP client/remote session key (includes session 1)'

reject_change "SET session_replication_role = replica;
    INSERT INTO schedules (target_type, agent_id, acp_session_id, description, cron, trigger_at, created_at) VALUES
        ('agent', 2, NULL, 'child cron', '0 4 * * *', '2026-12-08 04:00Z', now()),
        ('agent', 3, NULL, 'other child', NULL, '2026-12-08 05:00Z', now()),
        ('agent', 98, NULL, 'orphan agent', NULL, NULL, now()),
        ('acp_session', NULL, 99, 'orphan ACP', NULL, NULL, now());" \
    '4 invalid Schedule target(s)'
require_diagnostic '"schedule_id":7,"target_type":"agent","agent_id":2,"root_agent_id":1,"acp_session_id":null,"description":"child cron","cron":"0 4 * * *","trigger_at":"2026-12-08T04:00:00+00:00","reason":"child agent"'
require_diagnostic '"schedule_id":8,"target_type":"agent","agent_id":3,"root_agent_id":1'
require_diagnostic '"schedule_id":9,"target_type":"agent","agent_id":98,"root_agent_id":null'
require_diagnostic '"schedule_id":10,"target_type":"acp_session","agent_id":null,"root_agent_id":null,"acp_session_id":99'
printf 'Passed complete child and orphan Schedule diagnostics\n'

# Block the old table drop, after the data, sequence, and FKs were changed.
reject_change 'CREATE VIEW late_blocker AS SELECT acp_session_id FROM acp_sessions;' \
    'cannot drop table acp_sessions because other objects depend on it'
legacy_sql 'DROP VIEW late_blocker;'
migrate
printf 'Passed retry after removing the late DDL blocker\n'

reload
legacy_sql "DELETE FROM schedules WHERE target_type = 'acp_session'; DELETE FROM acp_sessions;"
migrate
[[ "$(db -Atc "SELECT nextval('\"$schema\".acp_session_id_seq');")" == 1 ]] ||
    fail 'Empty ACP table did not start the sequence at 1'
printf 'Passed empty ACP sequence initialization; all PG 17 migration checks passed\n'
