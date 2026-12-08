#!/usr/bin/env bash
# PostgreSQL 17 and Git tag v0.11.7 are required. Only historical DDL is extracted;
# PostgresAcpStoreTest compares the migrated schema to fresh Kotlin ensureSchema.
set -euo pipefail
here="$(cd -- "$(dirname -- "$0")" && pwd)"
repo="$(cd -- "$here/../.." && pwd)"
schema='sessions fixture'
pg() { env -i PATH="$PATH" LC_ALL=C "$@"; }
root="$(mktemp -d /tmp/kodex-sessions-manually-renamed.XXXXXX)"
cleanup() {
    if [[ -f "$root/data/postmaster.pid" ]] && ! pg pg_ctl -D "$root/data" -m immediate -w stop >/dev/null; then
        printf 'Could not stop fixture cluster; left at %s\n' "$root" >&2
        return 1
    fi
    rm -rf -- "$root"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

emit_ddl() {
    awk -v start="$1" -v types="$2" '
        !inside && index($0, start) { inside = 1; next }
        !inside { next }
        multi && /^[[:space:]]*"""\.trimIndent\(\),[[:space:]]*$/ { multi = 0; print ";"; next }
        multi { gsub(/\$(CommitTypes|CommitTypeCheckValues)/, types); print; next }
        /^[[:space:]]*"""[[:space:]]*$/ { multi = 1; next }
        /^[[:space:]]*"[^"]*",$/ { sub(/^[[:space:]]*"/, ""); sub(/",$/, ";"); print; next }
        /^[[:space:]]*(\/\/.*)?$/ { next }
        /^[[:space:]]*\)$/ { done = 1; exit }
        { print "Unrecognized Kotlin DDL entry: " $0 > "/dev/stderr"; exit 1 }
        END { if (!done) exit 1 }
    ' "$3"
}
wire_names() {
    sed -nE "/enum class $1[(]/,/public companion object/ s/^[[:space:]]+[[:alnum:]_]+\\(\"([a-z0-9_]+)\",.*/'\\1'/p" "$2" | paste -sd, -
}
core='agent-storage/postgres/src/main/kotlin/io/github/stream29/kodex/agentstorage/postgres/PostgresSchema.kt'
agent='agent-storage/clean-models/src/specMain/kotlin/io/github/stream29/kodex/agentstorage/cleanmodels/stable/AgentCommit.kt'
acp='acp/backend/src/main/kotlin/io/github/stream29/kodex/acp/backend/AcpPersistence.kt'
model='acp/contract/src/specMain/kotlin/io/github/stream29/kodex/acp/contract/AcpCommits.kt'
for path in "$core" "$agent" "$acp" "$model"; do
    git --no-pager -C "$repo" show "v0.11.7:$path" > "$root/$(basename "$path")"
done
old_agent="$(wire_names AgentCommitType "$root/AgentCommit.kt")"
old_acp="$(wire_names AcpCommitType "$root/AcpCommits.kt")"
[[ -n "$old_agent" && -n "$old_acp" ]]
{
    emit_ddl 'private val CoreDdl = listOf(' "$old_agent" "$root/PostgresSchema.kt"
    emit_ddl 'public val Statements: List<String> = listOf(' "$old_acp" "$root/AcpPersistence.kt"
} > "$root/old.sql"

if [[ "${1:-}" == --emit-v0.11.7-ddl ]]; then
    cat "$root/old.sql"
    exit
fi
[[ $# == 0 ]] || { echo "Unexpected arguments: $*" >&2; exit 1; }
[[ "$(pg postgres --version)" == *' 17.'* ]] || { echo 'PostgreSQL 17 required' >&2; exit 1; }
pg initdb -D "$root/data" -U fixture_role -A trust --locale=C --encoding=UTF8 >/dev/null
pg pg_ctl -D "$root/data" -l "$root/postgres.log" \
    -o "-p 5432 -c listen_addresses='' -c unix_socket_directories=$root -c unix_socket_permissions=0700 -c timezone=UTC" -w start >/dev/null
conn=(--host="$root" --port=5432 --username=fixture_role --no-password)
db() { pg psql -X -q --set=ON_ERROR_STOP=1 "${conn[@]}" --dbname=postgres "$@"; }
dump() { pg pg_dump "${conn[@]}" --schema="\"$schema\"" "$@" | sed '/^\\restrict /d; /^\\unrestrict /d'; }
migrate() { db -v "target_schema=$schema" -f "$here/sessions-manually-renamed.sql"; }

reload() {
    db -c 'DROP SCHEMA IF EXISTS "sessions fixture" CASCADE' >/dev/null
    {
        printf 'CREATE SCHEMA "%s"; SET search_path TO "%s";\n' "$schema" "$schema"
        cat "$root/old.sql"
    } | db
    db <<'SQL'
SET search_path TO "sessions fixture";
INSERT INTO agents (agent_id, root_agent_id) VALUES (1, 1);
INSERT INTO sessions (kind, root_agent_id, environment_id, name, cwd, created_at, updated_at)
VALUES ('built_in', 1, 'env', 'Built-in session', '/', now(), now());
INSERT INTO acp_client_configs (config_id, name, environment_id, command, updated_at) VALUES ('c', 'client', 'env', 'cmd', now());
INSERT INTO sessions (kind, acp_session_id, client_config_id, name, cwd, created_at, updated_at)
VALUES ('acp', 1, 'c', 'ACP session', '/', now(), now());
INSERT INTO acp_session_runtime (acp_session_id, client_config_id, external_session_id) VALUES (1, 'c', 'remote');
SQL
}
expect_failure() {
    local message="$1"; shift
    dump --dbname=postgres > "$root/before.sql"
    if "$@" > "$root/error.log" 2>&1; then echo "Unexpected success: $message" >&2; exit 1; fi
    grep -F -- "$message" "$root/error.log" >/dev/null || { cat "$root/error.log" >&2; exit 1; }
    dump --dbname=postgres > "$root/after.sql"
    diff -u "$root/before.sql" "$root/after.sql"
    printf 'Passed rejection and rollback: %s\n' "$message"
}

reload
migrate
[[ "$(db -tA -c "SELECT count(*) FROM \"$schema\".sessions WHERE manually_renamed = FALSE")" == "2" ]]
db -c "UPDATE \"$schema\".sessions SET manually_renamed = TRUE WHERE acp_session_id = 1"
[[ "$(db -tA -c "SELECT manually_renamed FROM \"$schema\".sessions WHERE acp_session_id = 1")" == "t" ]]
[[ "$(db -tA -c "SELECT manually_renamed FROM \"$schema\".sessions WHERE root_agent_id = 1")" == "f" ]]
printf 'Passed v0.11.7 cutover and default preservation\n'

expect_failure 'manually_renamed column already exists' migrate
reload
expect_failure 'Pass -v target_schema=' db -f "$here/sessions-manually-renamed.sql"
expect_failure 'target_schema must name an existing, accessible schema' db -v target_schema= -f "$here/sessions-manually-renamed.sql"
db -c "CREATE TABLE \"$schema\".acp_submit_commands (id integer)"
expect_failure 'expected post-control-queue unified sessions schema' migrate
reload
db -c "DROP VIEW \"$schema\".acp_sessions"
expect_failure 'expected post-control-queue unified sessions schema' migrate
printf 'Passed all sessions-manually-renamed migration checks\n'
