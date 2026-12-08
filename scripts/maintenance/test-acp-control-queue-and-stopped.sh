#!/usr/bin/env bash
# PostgreSQL 17 and Git tag v0.11.5 are required. Only historical DDL is extracted;
# PostgresAcpStoreTest compares the migrated schema to fresh Kotlin ensureSchema.
set -euo pipefail
here="$(cd -- "$(dirname -- "$0")" && pwd)"
repo="$(cd -- "$here/../.." && pwd)"
schema='acp fixture'
pg() { env -i PATH="$PATH" LC_ALL=C "$@"; }
root="$(mktemp -d /tmp/kodex-acp-controls.XXXXXX)"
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
# Extract only recognized Kotlin SQL literal list entries; fail closed if the source changes.
emit_ddl() {
    awk -v start="$1" -v types="$2" '
        !inside && index($0, start) { inside = 1; next }
        !inside { next }
        multi && /^[[:space:]]*"""\.trimIndent\(\),[[:space:]]*$/ { multi = 0; print ";"; next }
        multi { gsub(/\$(CommitTypes|CommitTypeCheckValues)/, types); print; next }
        /^[[:space:]]*"""[[:space:]]*$/ { multi = 1; next }
        /^[[:space:]]*"[^"]*",$/ { sub(/^[[:space:]]*"/, ""); sub(/",$/, ";"); print; next }
        /^[[:space:]]*(\/\/.*)?$/ { next }
        /^[[:space:]]*\)( \+ AcpSubmitSchema)?$/ { done = 1; exit }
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
ledger='acp/backend/src/main/kotlin/io/github/stream29/kodex/acp/backend/AcpSubmitLedger.kt'
for path in "$core" "$agent" "$acp" "$model" "$ledger"; do
    git --no-pager -C "$repo" show "v0.11.5:$path" > "$root/$(basename "$path")"
done
old_agent="$(wire_names AgentCommitType "$root/AgentCommit.kt")"
old_acp="$(wire_names AcpCommitType "$root/AcpCommits.kt")"
[[ -n "$old_agent" && -n "$old_acp" ]]
{
    emit_ddl 'private val CoreDdl = listOf(' "$old_agent" "$root/PostgresSchema.kt"
    emit_ddl 'public val Statements: List<String> = listOf(' "$old_acp" "$root/AcpPersistence.kt"
    emit_ddl 'internal val AcpSubmitSchema = listOf(' '' "$root/AcpSubmitLedger.kt"
} > "$root/old.sql"

if [[ "${1:-}" == --emit-v0.11.5-ddl ]]; then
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
migrate() { db -v "target_schema=$schema" -f "$here/acp-control-queue-and-stopped.sql"; }

reload() {
    db -c 'DROP SCHEMA IF EXISTS "acp fixture" CASCADE' >/dev/null
    {
        printf 'CREATE SCHEMA "%s"; SET search_path TO "%s";\n' "$schema" "$schema"
        cat "$root/old.sql"
    } | db
    db <<'SQL'
SET search_path TO "acp fixture";
INSERT INTO acp_client_configs (config_id,name,environment_id,command,updated_at) VALUES ('c','client','env','cmd',now());
INSERT INTO sessions (kind,acp_session_id,client_config_id,cwd,created_at,updated_at) VALUES ('acp',1,'c','/',now(),now());
INSERT INTO acp_session_runtime (acp_session_id,client_config_id,external_session_id) VALUES (1,'c','remote');
INSERT INTO acp_session_commits VALUES (1,0,'user_message',now(),'{"text":"hello"}',NULL), (1,1,'tool_call',now(),'{}','receipt');
INSERT INTO acp_submit_commands (acp_session_id,command_id,operation_id,stop_and_submit,revision,pending,handoff,command_json) VALUES (1,'settled','op',false,1,false,false,'{}');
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
dump --dbname=postgres --data-only --exclude-table='"acp fixture".acp_submit_commands' > "$root/data-before"
migrate
dump --dbname=postgres --data-only --exclude-table='"acp fixture".acp_submit_commands' > "$root/data-after"
diff -u "$root/data-before" "$root/data-after"
printf 'Passed v0.11.5 data preservation\n'
db -c "INSERT INTO \"$schema\".acp_session_commits VALUES (1,2,'stopped',now(),'{}',NULL)"
if db -c "INSERT INTO \"$schema\".acp_session_commits VALUES (1,3,'invalid',now(),'{}',NULL)" > "$root/error.log" 2>&1; then
    echo 'Invalid commit type accepted' >&2; exit 1
fi
grep -F 'check constraint' "$root/error.log" >/dev/null
expect_failure 'expected the validated old commit type constraint' migrate
reload
expect_failure 'Pass -v target_schema=' db -f "$here/acp-control-queue-and-stopped.sql"
expect_failure 'target_schema must name an existing, accessible schema' db -v target_schema= -f "$here/acp-control-queue-and-stopped.sql"
db -c 'UPDATE "acp fixture".acp_submit_commands SET pending = true'
expect_failure 'pending submit commands must be drained' migrate
reload
db -c 'CREATE VIEW "acp fixture".ledger_dependency AS SELECT * FROM "acp fixture".acp_submit_commands'
expect_failure 'cannot drop table' migrate
reload
db -c 'DROP VIEW "acp fixture".acp_sessions'
expect_failure 'expected unified sessions schema' migrate
# The older pre-unification fixture must also be rejected without changes.
db -c 'CREATE DATABASE legacy_schema'
db --dbname=legacy_schema -f "$here/unify-sessions-table-fixture.sql"
pg pg_dump "${conn[@]}" --dbname=legacy_schema --schema='"unify fixture"' | sed '/^\\restrict /d; /^\\unrestrict /d' > "$root/legacy-before"
if db --dbname=legacy_schema -v 'target_schema=unify fixture' -f "$here/acp-control-queue-and-stopped.sql" > "$root/error.log" 2>&1; then
    echo 'Unexpected success on pre-unification schema' >&2; exit 1
fi
grep -F 'expected unified sessions schema' "$root/error.log" >/dev/null
pg pg_dump "${conn[@]}" --dbname=legacy_schema --schema='"unify fixture"' | sed '/^\\restrict /d; /^\\unrestrict /d' > "$root/legacy-after"
diff -u "$root/legacy-before" "$root/legacy-after"
reload
db -c 'DROP TABLE "acp fixture".acp_submit_commands'
migrate
printf 'All isolated PostgreSQL 17 migration checks passed\n'
