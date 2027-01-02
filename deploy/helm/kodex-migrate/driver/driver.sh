#!/bin/sh
# HU39 R3 unidirectional thin POSIX SQL migration driver (postgres:17-bookworm).
#
# Executed as the fixed container entrypoint of `kodex-migrate-<OP_ID>-s<STEP_SEQ>`:
#   /bin/sh /mnt/migration/driver/driver.sh
#
# Hard guarantees (HU39 R3 §4 L42-45 & §5 L49):
# - Strict POSIX /bin/sh (zero bashisms, zero Python, zero eval, zero pods/exec, zero decision.sh,
#   zero continue/reverse/seal/abandon-window state machine).
# - Pod schedulingGate ensures the container starts only after H3 has verified unique Job/Pod UID,
#   owner, image, and immutable material and removed the gate on the original unscheduled Pod.
# - Runs ONE unidirectional `psql -X -qAt -v ON_ERROR_STOP=1` invocation (NEVER `-1`, NEVER `-c`),
#   passing whitelisted `\set` variables and `\i <entry_sql>` from `cd "$MOUNT_DIR"` so relative
#   `\ir` includes resolve inside the single-volume immutable material mount.
# - Writes the original container termination message (`<= 2048` UTF-8 bytes) to
#   `${KODEX_TERMINATION_LOG_PATH:-/dev/termination-log}` ONLY after `psql` exits 0 AND stdout
#   contains exactly one canonical post-COMMIT JSON summary line matching the step stage and
#   carrying counts; missing, duplicate, truncated, mismatched, or non-zero outcomes leave the
#   termination message unwritten and fail closed with exit 78.

set -euf
umask 077
LC_ALL=C
LANG=C
PATH="/usr/local/bin:/usr/bin:/bin"
export LC_ALL LANG PATH

CR_CHAR=$(printf '\r')

EXIT_OK=0
EXIT_FAILED=78
MAX_TERM_BYTES=2048
MAX_SUMMARY_BYTES=1024

WORK_DIR="${KODEX_MIGRATION_WORK_DIR:-${HOME:-/run/kodex-migration}}"
MOUNT_DIR="${KODEX_MIGRATION_MOUNT_DIR:-/mnt/migration}"
TERM_LOG_PATH="${KODEX_TERMINATION_LOG_PATH:-/dev/termination-log}"

OP_ID="${KODEX_OPERATION_ID:-}"
STEP_SEQ="${KODEX_ACTIVE_STEP_SEQ:-}"
PLAN_SHA="${KODEX_PLAN_SHA256:-}"
JOB_NAME="${KODEX_SQL_JOB_NAME:-}"
POD_NAME="${KODEX_POD_NAME:-}"
POD_UID="${KODEX_POD_UID:-}"

STEP_NAME="${KODEX_STEP_NAME:-}"
STEP_DIRECTION="${KODEX_STEP_DIRECTION:-}"
STEP_STAGE="${KODEX_STEP_STAGE:-}"
STEP_SCRIPT_REL="${KODEX_STEP_SCRIPT_PATH:-}"
STEP_EDGE_REL="${KODEX_STEP_EDGE_SQL_PATH:-}"
STEP_BUNDLE_SHA="${KODEX_STEP_BUNDLE_SHA256:-}"
SOURCE_SCHEMA="${KODEX_SOURCE_SCHEMA:-}"
TARGET_SCHEMA="${KODEX_TARGET_SCHEMA:-}"

PG_SCHEMA="${KODEX_PG_SCHEMA:-}"
PG_APP_ROLE="${KODEX_PG_APP_ROLE:-}"
PG_RO_ROLE="${KODEX_PG_RO_ROLE:-}"
ISO_REF="${KODEX_ISOLATION_RECEIPT_REF:-}"
REDIS_REF="${KODEX_REDIS_DRAIN_RECEIPT_REF:-}"

BATCH_MAX_BATCHES="${KODEX_BATCH_MAX_BATCHES:-}"
BATCH_MAX_DURATION_SEC="${KODEX_BATCH_MAX_DURATION_SECONDS:-}"
BATCH_MAX_BYTES="${KODEX_BATCH_MAX_BYTES:-}"

LOCK_TIMEOUT_SEC="${KODEX_LOCK_TIMEOUT_SECONDS:-30}"
STMT_BUDGET_SEC="${KODEX_STATEMENT_BUDGET_SECONDS:-420}"
SOCK_TIMEOUT_SEC="${KODEX_SOCKET_TIMEOUT_SECONDS:-480}"
JOB_DEADLINE_SEC="${KODEX_JOB_ACTIVE_DEADLINE_SECONDS:-600}"

fail_closed() {
    printf 'driver.sh failed: %s\n' "$1" >&2
    exit "$EXIT_FAILED"
}

handle_signal() {
    fail_closed "signal received before committed canonical summary"
}

trap 'handle_signal' INT TERM HUP

is_lower_hex_64() {
    _h64_v="$1"
    [ "${#_h64_v}" -eq 64 ] || return 1
    case "$_h64_v" in
        *[!0-9a-f]*) return 1 ;;
        *) return 0 ;;
    esac
}

is_lower_uuid() {
    _uuid_v="$1"
    [ "${#_uuid_v}" -eq 36 ] || return 1
    case "$_uuid_v" in
        ????????-????-????-????-????????????) ;;
        *) return 1 ;;
    esac
    case "$_uuid_v" in
        *[!0-9a-f-]*) return 1 ;;
    esac
    _uuid_nodash=$(printf '%s' "$_uuid_v" | tr -d '-')
    [ "${#_uuid_nodash}" -eq 32 ] || return 1
    return 0
}

is_pos_int() {
    _pint_v="$1"
    [ -n "$_pint_v" ] || return 1
    [ "${#_pint_v}" -le 18 ] || return 1
    case "$_pint_v" in
        0*|*[!0-9]*) return 1 ;;
        *) return 0 ;;
    esac
}

is_nonneg_int32() {
    _u32_v="$1"
    [ -n "$_u32_v" ] || return 1
    [ "${#_u32_v}" -le 10 ] || return 1
    case "$_u32_v" in
        0) return 0 ;;
        0*|*[!0-9]*) return 1 ;;
    esac
    if [ "${#_u32_v}" -eq 10 ]; then
        [ "$_u32_v" -le 2147483647 ] 2>/dev/null || return 1
    fi
    return 0
}

is_strict_three_part_version() {
    _tpv_v="$1"
    [ -n "$_tpv_v" ] && [ "${#_tpv_v}" -le 32 ] || return 1
    case "$_tpv_v" in
        *[!0-9.]*) return 1 ;;
        .*|*.|*..*) return 1 ;;
    esac
    _tpv_p1="${_tpv_v%%.*}"
    _tpv_rest="${_tpv_v#*.}"
    [ "$_tpv_rest" != "$_tpv_v" ] || return 1
    _tpv_p2="${_tpv_rest%%.*}"
    _tpv_p3="${_tpv_rest#*.}"
    [ "$_tpv_p3" != "$_tpv_rest" ] || return 1
    case "$_tpv_p3" in
        *.*) return 1 ;;
    esac
    is_nonneg_int32 "$_tpv_p1" && is_nonneg_int32 "$_tpv_p2" && is_nonneg_int32 "$_tpv_p3"
}

is_canonical_schema_min_0240() {
    is_strict_three_part_version "$1" || return 1
    _min24_m1="${1%%.*}"
    _min24_rest="${1#*.}"
    _min24_m2="${_min24_rest%%.*}"
    if [ "$_min24_m1" -gt 0 ]; then
        return 0
    fi
    [ "$_min24_m2" -ge 24 ]
}

is_forbidden_placeholder() {
    _ph_low=$(printf '%s' "$1" | tr 'ABCDEFGHIJKLMNOPQRSTUVWXYZ' 'abcdefghijklmnopqrstuvwxyz')
    case "$_ph_low" in
        active|lock|true|false|yes|no|on|off|1|0|none|null|nil|n/a|na|todo|tbd|default|placeholder|example|test|dummy|unknown|pending|ok|approved|bypass|skip)
            return 0 ;;
        *) return 1 ;;
    esac
}

is_valid_op_id() {
    _op_v="$1"
    _op_len="${#_op_v}"
    [ "$_op_len" -ge 3 ] && [ "$_op_len" -le 35 ] || return 1
    case "$_op_v" in
        [a-z0-9]*[a-z0-9]) ;;
        *) return 1 ;;
    esac
    case "$_op_v" in
        *[!a-z0-9-]*) return 1 ;;
    esac
    if is_forbidden_placeholder "$_op_v"; then return 1; fi
    return 0
}

is_valid_step_name() {
    _st_v="$1"
    _st_len="${#_st_v}"
    [ "$_st_len" -ge 1 ] && [ "$_st_len" -le 63 ] || return 1
    case "$_st_v" in
        [a-z0-9]) return 0 ;;
        [a-z0-9]*[a-z0-9]) ;;
        *) return 1 ;;
    esac
    case "$_st_v" in
        *[!a-z0-9-]*) return 1 ;;
    esac
    return 0
}

is_valid_pod_name() {
    _pod_v="$1"
    _pod_len="${#_pod_v}"
    [ "$_pod_len" -ge 1 ] && [ "$_pod_len" -le 253 ] || return 1
    case "$_pod_v" in
        *[!a-z0-9.-]*) return 1 ;;
        [a-z0-9]*[a-z0-9]) return 0 ;;
        [a-z0-9]) return 0 ;;
        *) return 1 ;;
    esac
}

is_valid_pg_ident() {
    _pgid_v="$1"
    _pgid_len="${#_pgid_v}"
    [ "$_pgid_len" -ge 1 ] && [ "$_pgid_len" -le 63 ] || return 1
    case "$_pgid_v" in
        [A-Za-z_]*) ;;
        *) return 1 ;;
    esac
    case "$_pgid_v" in
        *[!A-Za-z0-9_]*) return 1 ;;
    esac
    return 0
}

is_valid_external_ref() {
    _ref_v="$1"
    _ref_len="${#_ref_v}"
    [ "$_ref_len" -ge 3 ] && [ "$_ref_len" -le 256 ] || return 1
    case "$_ref_v" in
        *[!A-Za-z0-9._:@/+=-]*) return 1 ;;
    esac
    if is_forbidden_placeholder "$_ref_v"; then return 1; fi
    return 0
}

verify_edge_sql_file() {
    _edge_file="$1"
    _exp_src="$2"
    _exp_dst="$3"
    [ -f "$_edge_file" ] && [ ! -L "$_edge_file" ] \
        || fail_closed "missing regular edge.sql for structural edge"
    _line_no=0
    _l1=""
    _l2=""
    _line=""
    while IFS= read -r _line; do
        _line_no=$(( _line_no + 1 ))
        case "$_line" in
            *"$CR_CHAR"*) fail_closed "edge.sql must use LF endings only" ;;
        esac
        if [ "$_line_no" -eq 1 ]; then _l1="$_line"; fi
        if [ "$_line_no" -eq 2 ]; then _l2="$_line"; fi
    done <"$_edge_file"
    [ -z "$_line" ] || fail_closed "edge.sql must end with LF"
    [ "$_line_no" -eq 2 ] || fail_closed "edge.sql must contain exact 2 lines"
    [ "$_l1" = "\\set edge_source ${_exp_src}" ] || fail_closed "edge.sql edge_source mismatches plan"
    [ "$_l2" = "\\set edge_target ${_exp_dst}" ] || fail_closed "edge.sql edge_target mismatches plan"
}

# ---------------------------------------------------------------------------
# Phase 0: Strict identity, stage/direction, material, PG, and timeout fence
# ---------------------------------------------------------------------------

[ "$#" -eq 0 ] || fail_closed "driver.sh accepts no CLI arguments"

is_valid_op_id "$OP_ID" || fail_closed "invalid KODEX_OPERATION_ID"
is_pos_int "$STEP_SEQ" && [ "$STEP_SEQ" -le 9999 ] || fail_closed "invalid KODEX_ACTIVE_STEP_SEQ"
is_lower_hex_64 "$PLAN_SHA" || fail_closed "invalid KODEX_PLAN_SHA256"
[ "$JOB_NAME" = "kodex-migrate-${OP_ID}-s${STEP_SEQ}" ] || fail_closed "KODEX_SQL_JOB_NAME mismatches operationId+activeStepSeq"
[ "${#JOB_NAME}" -le 57 ] || fail_closed "KODEX_SQL_JOB_NAME exceeds 57 characters"
is_valid_pod_name "$POD_NAME" || fail_closed "invalid KODEX_POD_NAME"
is_lower_uuid "$POD_UID" || fail_closed "invalid KODEX_POD_UID"

is_valid_step_name "$STEP_NAME" || fail_closed "invalid KODEX_STEP_NAME"
is_lower_hex_64 "$STEP_BUNDLE_SHA" || fail_closed "invalid KODEX_STEP_BUNDLE_SHA256"

case "$STEP_DIRECTION:$STEP_STAGE" in
    forward:expand|forward:upgrade|forward:switch|forward:clean|forward:contract|rollback:rollback-expand|rollback:rollback) ;;
    *) fail_closed "invalid KODEX_STEP_DIRECTION / KODEX_STEP_STAGE pair" ;;
esac

EXPECTED_SCRIPT_REL="scripts/maintenance/${STEP_NAME}/${STEP_STAGE}.sql"
[ "$STEP_SCRIPT_REL" = "$EXPECTED_SCRIPT_REL" ] || fail_closed "KODEX_STEP_SCRIPT_PATH mismatches step name/stage"

[ -d "$MOUNT_DIR" ] && [ ! -L "$MOUNT_DIR" ] || fail_closed "material mount directory missing"
[ ! -e "${MOUNT_DIR}/driver/decision.sh" ] || fail_closed "obsolete decision.sh is forbidden in material mount"

ENTRY_SQL="${MOUNT_DIR}/${STEP_SCRIPT_REL}"
[ -f "$ENTRY_SQL" ] && [ ! -L "$ENTRY_SQL" ] || fail_closed "entry SQL script missing or symlink"

# Verify schema coordinates and edge.sql when structural transition (P2-3: 32 -> 33 strictly forbidden).
IS_BCLASS_V24_EDGE=0
case "$SOURCE_SCHEMA" in
    33) ;;
    *) is_canonical_schema_min_0240 "$SOURCE_SCHEMA" || fail_closed "invalid KODEX_SOURCE_SCHEMA (must be 33 or canonical >= 0.24.0)" ;;
esac
case "$TARGET_SCHEMA" in
    33) ;;
    *) is_canonical_schema_min_0240 "$TARGET_SCHEMA" || fail_closed "invalid KODEX_TARGET_SCHEMA (must be 33 or canonical >= 0.24.0)" ;;
esac

if [ "$SOURCE_SCHEMA" = "33" ] && [ "$TARGET_SCHEMA" = "0.24.0" ]; then
    IS_BCLASS_V24_EDGE=1
    [ "$STEP_NAME" = "to-0-24-0" ] || fail_closed "33 -> 0.24.0 requires KODEX_STEP_NAME=to-0-24-0"
elif [ "$SOURCE_SCHEMA" = "33" ] && [ "$TARGET_SCHEMA" != "33" ]; then
    fail_closed "legacy PG33 permits ONLY same-schema 33 -> 33 or unique structural edge 33 -> 0.24.0"
elif [ "$SOURCE_SCHEMA" != "33" ] && [ "$TARGET_SCHEMA" = "33" ]; then
    fail_closed "cannot transition from canonical schema to legacy integer 33"
fi

if [ "$STEP_STAGE" = "switch" ] || [ "$STEP_STAGE" = "clean" ]; then
    [ "$IS_BCLASS_V24_EDGE" -eq 1 ] || fail_closed "stage=${STEP_STAGE} is permitted ONLY on unique B-class edge 33 -> 0.24.0"
fi

if [ "$SOURCE_SCHEMA" != "$TARGET_SCHEMA" ]; then
    EXPECTED_EDGE_REL="scripts/maintenance/${STEP_NAME}/edge.sql"
    [ "$STEP_EDGE_REL" = "$EXPECTED_EDGE_REL" ] || fail_closed "structural edge requires KODEX_STEP_EDGE_SQL_PATH"
    _edge_src="$SOURCE_SCHEMA"
    if [ "$_edge_src" = "33" ]; then _edge_src="legacy33"; fi
    verify_edge_sql_file "${MOUNT_DIR}/${STEP_EDGE_REL}" "$_edge_src" "$TARGET_SCHEMA"
else
    [ -z "$STEP_EDGE_REL" ] || fail_closed "same-schema step forbids KODEX_STEP_EDGE_SQL_PATH"
fi

# Validate PG connection & whitelisted psql variables (never inspect/echo PGPASSWORD value).
# P1-8: Fail closed if any unapproved libpq/psql override env var (e.g. PGHOSTADDR, PGSERVICE,
# PGSERVICEFILE, PGSYSCONFDIR, PGPASSFILE, PGOPTIONS, PSQLRC) is present in the container environment,
# while permitting official postgres:17-bookworm image build metadata (PG_MAJOR, PG_VERSION, PGDATA)
# which have no libpq client connection effect and are unset before launching psql.
if ! env | awk -F= '
    /^(PG|PSQL)/ {
        k = $1
        if (k != "PGHOST" && k != "PGPORT" && k != "PGDATABASE" && k != "PGUSER" && k != "PGPASSWORD" && k != "PGSSLMODE" && k != "PGSSLROOTCERT" && k != "PG_MAJOR" && k != "PG_VERSION" && k != "PGDATA") {
            printf "forbidden libpq/psql env var: %s\n", k > "/dev/stderr"
            bad = 1
        }
    }
    END { exit(bad ? 1 : 0) }
'; then
    fail_closed "unapproved PG*/PSQL* libpq override environment variable detected"
fi
[ -n "${PGHOST:-}" ] && [ -n "${PGPORT:-}" ] && [ -n "${PGDATABASE:-}" ] && [ -n "${PGUSER:-}" ] \
    || fail_closed "missing required PGHOST/PGPORT/PGDATABASE/PGUSER"
[ -n "${PGPASSWORD:-}" ] || fail_closed "missing required PGPASSWORD secretKeyRef"
is_pos_int "${PGPORT}" || fail_closed "invalid PGPORT"
case "${PGSSLMODE:-}" in
    disable)
        [ -z "${PGSSLROOTCERT:-}" ] || fail_closed "PGSSLROOTCERT forbidden when PGSSLMODE=disable"
        ;;
    allow|prefer|require)
        if [ -n "${PGSSLROOTCERT:-}" ]; then
            [ -f "$PGSSLROOTCERT" ] || fail_closed "PGSSLROOTCERT file missing"
        fi
        ;;
    verify-ca|verify-full)
        [ -n "${PGSSLROOTCERT:-}" ] && [ -f "$PGSSLROOTCERT" ] \
            || fail_closed "PGSSLMODE verify-ca/verify-full requires PGSSLROOTCERT"
        ;;
    *)
        fail_closed "invalid PGSSLMODE"
        ;;
esac

is_valid_pg_ident "$PG_SCHEMA" || fail_closed "invalid KODEX_PG_SCHEMA"
case "$PG_SCHEMA" in
    pg_*|information_schema) fail_closed "forbidden system KODEX_PG_SCHEMA" ;;
esac
if [ -n "$PG_APP_ROLE" ]; then
    is_valid_pg_ident "$PG_APP_ROLE" || fail_closed "invalid KODEX_PG_APP_ROLE"
fi
if [ -n "$PG_RO_ROLE" ]; then
    is_valid_pg_ident "$PG_RO_ROLE" || fail_closed "invalid KODEX_PG_RO_ROLE"
fi
if [ -n "$PG_APP_ROLE" ] && [ "$PG_APP_ROLE" = "$PG_RO_ROLE" ]; then
    fail_closed "KODEX_PG_APP_ROLE must differ from KODEX_PG_RO_ROLE"
fi

if [ -n "$ISO_REF" ]; then
    is_valid_external_ref "$ISO_REF" || fail_closed "invalid KODEX_ISOLATION_RECEIPT_REF"
    [ "$ISO_REF" != "$OP_ID" ] || fail_closed "isolationReceiptRef must differ from operationId"
elif [ "$STEP_STAGE" = "upgrade" ] || [ "$STEP_STAGE" = "rollback" ] || [ "$STEP_STAGE" = "switch" ]; then
    fail_closed "stage=${STEP_STAGE} requires KODEX_ISOLATION_RECEIPT_REF"
fi

if [ -n "$REDIS_REF" ]; then
    is_valid_external_ref "$REDIS_REF" || fail_closed "invalid KODEX_REDIS_DRAIN_RECEIPT_REF"
    [ "$REDIS_REF" != "$OP_ID" ] || fail_closed "redisDrainReceiptRef must differ from operationId"
fi

if [ -n "$BATCH_MAX_BATCHES" ]; then
    is_pos_int "$BATCH_MAX_BATCHES" || fail_closed "invalid KODEX_BATCH_MAX_BATCHES"
fi
if [ -n "$BATCH_MAX_DURATION_SEC" ]; then
    is_pos_int "$BATCH_MAX_DURATION_SEC" && [ "$BATCH_MAX_DURATION_SEC" -lt 86400 ] \
        || fail_closed "invalid KODEX_BATCH_MAX_DURATION_SECONDS"
fi
if [ -n "$BATCH_MAX_BYTES" ]; then
    is_pos_int "$BATCH_MAX_BYTES" || fail_closed "invalid KODEX_BATCH_MAX_BYTES"
fi

is_pos_int "$LOCK_TIMEOUT_SEC" && is_pos_int "$STMT_BUDGET_SEC" \
    && is_pos_int "$SOCK_TIMEOUT_SEC" && is_pos_int "$JOB_DEADLINE_SEC" \
    || fail_closed "invalid timeout integer"
[ "$LOCK_TIMEOUT_SEC" -lt "$STMT_BUDGET_SEC" ] \
    && [ "$STMT_BUDGET_SEC" -lt "$SOCK_TIMEOUT_SEC" ] \
    && [ "$SOCK_TIMEOUT_SEC" -lt "$JOB_DEADLINE_SEC" ] \
    && [ "$JOB_DEADLINE_SEC" -le 86400 ] \
    || fail_closed "timeouts must satisfy lock < statement < socket < jobActiveDeadline <= 86400"

# P2-4: B-class 33 -> 0.24.0 expand/clean require all three batch budgets bounded below socket timeout.
if [ "$IS_BCLASS_V24_EDGE" -eq 1 ] && { [ "$STEP_STAGE" = "expand" ] || [ "$STEP_STAGE" = "clean" ]; }; then
    [ -n "$BATCH_MAX_BATCHES" ] && [ -n "$BATCH_MAX_DURATION_SEC" ] && [ -n "$BATCH_MAX_BYTES" ] \
        || fail_closed "B-class stage=${STEP_STAGE} requires all 3 budgets: maxBatches, maxDurationSeconds, maxBytes"
fi
if [ -n "$BATCH_MAX_DURATION_SEC" ]; then
    [ "$BATCH_MAX_DURATION_SEC" -lt "$SOCK_TIMEOUT_SEC" ] \
        || fail_closed "KODEX_BATCH_MAX_DURATION_SECONDS must be strictly less than KODEX_SOCKET_TIMEOUT_SECONDS"
fi

command -v psql >/dev/null 2>&1 || fail_closed "required psql binary missing"
command -v awk >/dev/null 2>&1 || fail_closed "required awk binary missing"
command -v timeout >/dev/null 2>&1 || fail_closed "required timeout binary missing"

CONNECT_TIMEOUT_SEC="$LOCK_TIMEOUT_SEC"
if [ "$CONNECT_TIMEOUT_SEC" -gt 30 ]; then
    CONNECT_TIMEOUT_SEC=30
fi
TCP_USER_TIMEOUT_MS=$(( SOCK_TIMEOUT_SEC * 1000 ))
if [ "$TCP_USER_TIMEOUT_MS" -gt 2147483647 ]; then
    TCP_USER_TIMEOUT_MS=2147483647
fi
# P2-4: Jointly derive keepalive idle/interval/count within Linux TCP_KEEPCNT <= 127
# and TCP_KEEPIDLE/TCP_KEEPINTVL <= 32767 across the full allowed socketTimeoutSeconds range (3..86399).
KA_MAX_COUNT=127
if [ "$SOCK_TIMEOUT_SEC" -le 15 ]; then
    KA_IDLE=1
    KA_INTERVAL=1
    KA_COUNT=$(( SOCK_TIMEOUT_SEC - KA_IDLE ))
    if [ "$KA_COUNT" -lt 2 ]; then KA_COUNT=2; fi
elif [ "$SOCK_TIMEOUT_SEC" -le 45 ]; then
    KA_IDLE=5
    KA_INTERVAL=5
    KA_COUNT=$(( (SOCK_TIMEOUT_SEC - KA_IDLE) / KA_INTERVAL ))
    if [ "$KA_COUNT" -lt 2 ]; then KA_COUNT=2; fi
else
    KA_IDLE=15
    KA_INTERVAL=10
    _ka_rem=$(( SOCK_TIMEOUT_SEC - KA_IDLE ))
    KA_COUNT=$(( _ka_rem / KA_INTERVAL ))
    if [ "$KA_COUNT" -gt "$KA_MAX_COUNT" ]; then
        KA_INTERVAL=$(( (_ka_rem + KA_MAX_COUNT - 1) / KA_MAX_COUNT ))
        KA_COUNT=$(( _ka_rem / KA_INTERVAL ))
    fi
    if [ "$KA_COUNT" -lt 3 ]; then KA_COUNT=3; fi
    if [ "$KA_COUNT" -gt "$KA_MAX_COUNT" ]; then KA_COUNT="$KA_MAX_COUNT"; fi
fi
[ "$KA_IDLE" -ge 1 ] && [ "$KA_IDLE" -le 32767 ] \
    && [ "$KA_INTERVAL" -ge 1 ] && [ "$KA_INTERVAL" -le 32767 ] \
    && [ "$KA_COUNT" -ge 1 ] && [ "$KA_COUNT" -le "$KA_MAX_COUNT" ] \
    || fail_closed "computed TCP keepalive parameters exceed Linux socket limits"

[ -d "$WORK_DIR" ] && [ ! -L "$WORK_DIR" ] || fail_closed "private work directory missing"
IO_DIR="${WORK_DIR}/io"
mkdir -p "$IO_DIR" "${WORK_DIR}/tmp"
chmod 0700 "$IO_DIR" "${WORK_DIR}/tmp"
PSQL_IN="${IO_DIR}/psql.in"
PSQL_OUT="${IO_DIR}/psql.out"
PSQL_ERR="${IO_DIR}/psql.err"
TERM_TMP="${IO_DIR}/termination.json"

# ---------------------------------------------------------------------------
# Phase 1: Build whitelisted psql control script aligned with RMF38 & V0240M38
# ---------------------------------------------------------------------------

{
    printf '\\set ON_ERROR_STOP on\n'
    printf '\\set ON_ERROR_ROLLBACK off\n'
    printf '\\set AUTOCOMMIT on\n'
    # Canonical RMF38 _rolling-template & V0240M38 variable contract (P1-9).
    printf "\\set expected_db '%s'\n" "$PGDATABASE"
    printf "\\set target_schema '%s'\n" "$PG_SCHEMA"
    printf "\\set app_role '%s'\n" "$PG_APP_ROLE"
    printf "\\set read_only_role '%s'\n" "$PG_RO_ROLE"
    printf "\\set expected_source_version '%s'\n" "$SOURCE_SCHEMA"
    printf "\\set target_version '%s'\n" "$TARGET_SCHEMA"
    printf "\\set lock_timeout '%ss'\n" "$LOCK_TIMEOUT_SEC"
    printf "\\set statement_timeout '%ss'\n" "$STMT_BUDGET_SEC"
    printf "\\set cic_statement_timeout '%ss'\n" "$STMT_BUDGET_SEC"
    printf "\\set validate_statement_timeout '%ss'\n" "$STMT_BUDGET_SEC"
    printf "\\set socket_timeout_seconds '%s'\n" "$SOCK_TIMEOUT_SEC"
    printf "\\set operation_id '%s'\n" "$OP_ID"
    printf "\\set active_step_seq '%s'\n" "$STEP_SEQ"
    printf "\\set plan_sha256 '%s'\n" "$PLAN_SHA"
    printf "\\set step_name '%s'\n" "$STEP_NAME"
    printf "\\set step_direction '%s'\n" "$STEP_DIRECTION"
    printf "\\set step_stage '%s'\n" "$STEP_STAGE"
    printf "\\set step_bundle_sha256 '%s'\n" "$STEP_BUNDLE_SHA"
    printf "\\set source_schema '%s'\n" "$SOURCE_SCHEMA"
    printf "\\set target_schema_version '%s'\n" "$TARGET_SCHEMA"
    if [ -n "$ISO_REF" ]; then
        printf "\\set isolation_receipt_ref '%s'\n" "$ISO_REF"
    fi
    if [ -n "$REDIS_REF" ]; then
        printf "\\set redis_drain_receipt_ref '%s'\n" "$REDIS_REF"
    fi
    if [ -n "$BATCH_MAX_BATCHES" ]; then
        printf "\\set batch_max_batches '%s'\n" "$BATCH_MAX_BATCHES"
        printf "\\set max_batches '%s'\n" "$BATCH_MAX_BATCHES"
        printf "\\set clean_max_batches '%s'\n" "$BATCH_MAX_BATCHES"
    fi
    if [ -n "$BATCH_MAX_DURATION_SEC" ]; then
        printf "\\set batch_max_duration_seconds '%s'\n" "$BATCH_MAX_DURATION_SEC"
        printf "\\set max_wall_seconds '%s'\n" "$BATCH_MAX_DURATION_SEC"
        printf "\\set clean_max_wall_seconds '%s'\n" "$BATCH_MAX_DURATION_SEC"
    fi
    if [ -n "$BATCH_MAX_BYTES" ]; then
        printf "\\set batch_max_bytes '%s'\n" "$BATCH_MAX_BYTES"
        printf "\\set clean_max_bytes '%s'\n" "$BATCH_MAX_BYTES"
    fi
    printf '\\i %s\n' "$ENTRY_SQL"
} >"$PSQL_IN"
chmod 0600 "$PSQL_IN"

# ---------------------------------------------------------------------------
# Phase 2: Execute single unidirectional `psql -X -qAt -v ON_ERROR_STOP=1`
# in an in-shell scrubbed environment (never placing PGPASSWORD in any external
# command argv, and unsetting PG_MAJOR/PG_VERSION/PGDATA plus all non-whitelisted
# ambient variables; P1-8) with enforced libpq connect/keepalive/tcp_user_timeout,
# session SQL timeouts, and hard wall-clock bound (P2-4).
# ---------------------------------------------------------------------------

CONN_OPTS="connect_timeout=${CONNECT_TIMEOUT_SEC} keepalives=1 keepalives_idle=${KA_IDLE} keepalives_interval=${KA_INTERVAL} keepalives_count=${KA_COUNT} tcp_user_timeout=${TCP_USER_TIMEOUT_MS}"

_psql_rc=0
(
    cd "$MOUNT_DIR" || exit "$EXIT_FAILED"
    _wd="$WORK_DIR"
    _ct="$CONNECT_TIMEOUT_SEC"
    _lt="$LOCK_TIMEOUT_SEC"
    _sb="$STMT_BUDGET_SEC"
    _st="$SOCK_TIMEOUT_SEC"
    _co="$CONN_OPTS"
    _pi="$PSQL_IN"
    _po="$PSQL_OUT"
    _pe="$PSQL_ERR"
    _env_keys=$(env | awk -F= '/^[A-Za-z_][A-Za-z0-9_]*=/{print $1}')
    for _k in $_env_keys; do
        case "$_k" in
            PATH|PGHOST|PGPORT|PGDATABASE|PGUSER|PGPASSWORD|PGSSLMODE|PGSSLROOTCERT)
                ;;
            *)
                unset "$_k" 2>/dev/null || true
                ;;
        esac
    done
    unset _k _env_keys
    if [ -z "${PGSSLROOTCERT:-}" ]; then
        unset PGSSLROOTCERT
    else
        export PGSSLROOTCERT
    fi
    export PATH PGHOST PGPORT PGDATABASE PGUSER PGPASSWORD PGSSLMODE
    export LC_ALL=C LANG=C HOME="$_wd" TMPDIR="${_wd}/tmp" \
        PGCONNECT_TIMEOUT="$_ct" \
        PGOPTIONS="-c lock_timeout=${_lt}s -c statement_timeout=${_sb}s"
    exec timeout -s TERM -k 5 "$_st" \
        psql -X -qAt -v ON_ERROR_STOP=1 "$_co" <"$_pi" >"$_po" 2>"$_pe"
) || _psql_rc=$?

if [ -s "$PSQL_ERR" ]; then
    cat "$PSQL_ERR" >&2
fi

if [ "$_psql_rc" -ne 0 ]; then
    fail_closed "psql exited non-zero (rc=${_psql_rc}); termination message not written"
fi

# ---------------------------------------------------------------------------
# Phase 3: Strict RFC 8259 canonical post-COMMIT summary validation & emission
# (P1-9: validates full JSON syntax, rejects duplicate keys, verifies closed
# schema/fields/non-negative integer counts, and enforces exact canonical JSON).
# ---------------------------------------------------------------------------

_nonempty=0
SUMMARY_LINE=""
while IFS= read -r _line || [ -n "$_line" ]; do
    if [ -n "$_line" ]; then
        _nonempty=$(( _nonempty + 1 ))
        if [ "$_nonempty" -eq 1 ]; then
            SUMMARY_LINE="$_line"
        fi
    fi
done <"$PSQL_OUT"

[ "$_nonempty" -eq 1 ] || fail_closed "expected exactly 1 canonical summary line on psql stdout, got ${_nonempty}"

case "$SUMMARY_LINE" in
    *"$CR_CHAR"*) fail_closed "canonical summary line must not contain CR" ;;
esac

_summary_bytes=$(printf '%s' "$SUMMARY_LINE" | wc -c | tr -d ' ')
[ "$_summary_bytes" -gt 2 ] && [ "$_summary_bytes" -le "$MAX_SUMMARY_BYTES" ] \
    || fail_closed "canonical summary line byte size out of bounds (${_summary_bytes})"

# Strict Bookworm mawk + POSIX awk RFC 8259 parser (zero {m,n} interval regex quantifiers),
# duplicate-key detector, per-(direction, stage) success outcome whitelist, and canonical comparator.
validate_canonical_summary() {
    awk \
        -v exp_dir="$STEP_DIRECTION" \
        -v exp_stage="$STEP_STAGE" \
        -v is_bclass="$IS_BCLASS_V24_EDGE" \
        -v exp_db="$PGDATABASE" \
        -v exp_schema="$PG_SCHEMA" \
        -v exp_op="$OP_ID" \
        -v exp_src="$SOURCE_SCHEMA" \
        -v exp_tgt="$TARGET_SCHEMA" \
    '
    function die(msg) {
        printf "summary validation failed: %s\n", msg > "/dev/stderr"
        exit 1
    }
    function clear_arr(arr,    k) {
        for (k in arr) delete arr[k]
    }
    function peek() {
        if (pos > len) return ""
        return substr(src, pos, 1)
    }
    function skip_ws(    c) {
        while (pos <= len) {
            c = substr(src, pos, 1)
            if (c == " " || c == "\t" || c == "\r" || c == "\n") pos++
            else break
        }
    }
    function is_hex4(s) {
        return (length(s) == 4 && s ~ /^[0-9A-Fa-f]+$/)
    }
    function parse_string(    start, ch, esc, hex, val) {
        if (peek() != "\"") die("expected string")
        start = pos
        pos++
        val = ""
        while (pos <= len) {
            ch = substr(src, pos, 1)
            if (ch == "\"") {
                pos++
                last_raw = substr(src, start, pos - start)
                return val
            }
            if (ch == "\\") {
                pos++
                if (pos > len) die("unterminated escape")
                esc = substr(src, pos, 1)
                if (esc == "\"" || esc == "\\" || esc == "/") {
                    val = val esc
                    pos++
                } else if (esc == "b" || esc == "f" || esc == "n" || esc == "r" || esc == "t") {
                    die("control escape forbidden in canonical summary string")
                } else if (esc == "u") {
                    hex = substr(src, pos + 1, 4)
                    if (!is_hex4(hex)) die("invalid unicode escape")
                    die("non-ASCII or unicode escape forbidden in canonical summary string")
                } else {
                    die("invalid JSON escape sequence")
                }
            } else {
                # Reject ASCII control characters (0x00..0x1F) and non-printable bytes (under LC_ALL=C).
                if (length(ch) != 1 || ch < " " || ch > "~") die("non-printable or control character in summary string")
                val = val ch
                pos++
            }
        }
        die("unterminated string")
    }
    function parse_nonneg_int(    start, ch, num_str) {
        start = pos
        ch = peek()
        if (ch == "0") {
            pos++
            if (pos <= len && substr(src, pos, 1) ~ /^[0-9.eE+-]$/) die("invalid leading zero or non-integer count")
            return "0"
        }
        if (ch !~ /^[1-9]$/) die("expected non-negative integer")
        while (pos <= len && substr(src, pos, 1) ~ /^[0-9]$/) pos++
        if (pos <= len && substr(src, pos, 1) ~ /^[.eE+-]$/) die("float or exponent forbidden for count")
        num_str = substr(src, start, pos - start)
        if (length(num_str) > 16) die("count integer exceeds safe JSON int range")
        if (length(num_str) == 16 && num_str > "9007199254740991") die("count integer exceeds 2^53-1")
        return num_str
    }
    function parse_bool() {
        if (substr(src, pos, 4) == "true") {
            pos += 4
            return "true"
        }
        if (substr(src, pos, 5) == "false") {
            pos += 5
            return "false"
        }
        die("expected boolean")
    }
    function sort_keys(arr, n,    i, j, tmp) {
        for (i = 2; i <= n; i++) {
            tmp = arr[i]
            j = i - 1
            while (j >= 1 && arr[j] > tmp) {
                arr[j + 1] = arr[j]
                j--
            }
            arr[j + 1] = tmp
        }
    }
    function json_escape_str(s,    out, i, ch) {
        out = "\""
        for (i = 1; i <= length(s); i++) {
            ch = substr(s, i, 1)
            if (ch == "\\" || ch == "\"") out = out "\\" ch
            else out = out ch
        }
        return out "\""
    }
    function parse_counts_obj(    k, v, n, i, key_list, out) {
        if (peek() != "{") die("counts must be a JSON object")
        pos++
        skip_ws()
        if (peek() == "}") die("counts object must be non-empty")
        n = 0
        clear_arr(count_seen)
        clear_arr(count_val)
        while (1) {
            skip_ws()
            k = parse_string()
            if (length(k) < 1 || length(k) > 64 || k !~ /^[A-Za-z][A-Za-z0-9_.-]*$/) die("invalid counts key: " k)
            if (k in count_seen) die("duplicate key in counts: " k)
            count_seen[k] = 1
            n++
            key_list[n] = k
            skip_ws()
            if (peek() != ":") die("expected colon in counts")
            pos++
            skip_ws()
            v = parse_nonneg_int()
            count_val[k] = v
            skip_ws()
            if (peek() == ",") {
                pos++
                continue
            }
            if (peek() == "}") {
                pos++
                break
            }
            die("expected comma or closing brace in counts")
        }
        sort_keys(key_list, n)
        out = "{"
        for (i = 1; i <= n; i++) {
            if (i > 1) out = out ","
            out = out json_escape_str(key_list[i]) ":" count_val[key_list[i]]
        }
        return out "}"
    }
    BEGIN {
        lines = 0
        pair = exp_dir ":" exp_stage
        if (pair == "forward:expand") {
            allowed_outcomes["expand_completed"] = 1
            allowed_outcomes["expand_completed_run_exact_verify_only_next"] = 1
            allowed_outcomes["expand_already_completed"] = 1
            already_outcomes["expand_already_completed"] = 1
            if (is_bclass == 1) {
                allowed_outcomes["expand_batch_completed"] = 1
                batch_outcomes["expand_batch_completed"] = 1
            }
        } else if (pair == "forward:upgrade") {
            allowed_outcomes["upgrade_completed"] = 1
            allowed_outcomes["upgrade_completed_run_exact_verify_only_next"] = 1
            allowed_outcomes["upgrade_already_completed"] = 1
            already_outcomes["upgrade_already_completed"] = 1
        } else if (pair == "forward:switch") {
            allowed_outcomes["switch_completed"] = 1
            allowed_outcomes["switch_completed_run_exact_verify_only_next"] = 1
            allowed_outcomes["switch_already_completed"] = 1
            already_outcomes["switch_already_completed"] = 1
        } else if (pair == "forward:clean") {
            allowed_outcomes["clean_completed"] = 1
            allowed_outcomes["clean_completed_run_exact_verify_only_next"] = 1
            allowed_outcomes["clean_already_completed"] = 1
            already_outcomes["clean_already_completed"] = 1
            if (is_bclass == 1) {
                allowed_outcomes["clean_batch_completed"] = 1
                batch_outcomes["clean_batch_completed"] = 1
            }
        } else if (pair == "forward:contract") {
            allowed_outcomes["contract_completed"] = 1
            allowed_outcomes["contract_completed_run_exact_verify_only_next"] = 1
            allowed_outcomes["contract_already_completed"] = 1
            already_outcomes["contract_already_completed"] = 1
        } else if (pair == "rollback:rollback-expand") {
            allowed_outcomes["rollback_expand_completed"] = 1
            allowed_outcomes["rollback_expand_completed_run_exact_verify_only_next"] = 1
            allowed_outcomes["rollback_expand_already_completed"] = 1
            already_outcomes["rollback_expand_already_completed"] = 1
        } else if (pair == "rollback:rollback") {
            allowed_outcomes["rollback_completed"] = 1
            allowed_outcomes["rollback_completed_run_exact_verify_only_next"] = 1
            allowed_outcomes["rollback_already_completed"] = 1
            already_outcomes["rollback_already_completed"] = 1
        } else {
            die("unsupported direction:stage pair: " pair)
        }
    }
    {
        lines++
        if (lines > 1) die("summary must be a single line")
        src = $0
        len = length(src)
        pos = 1
        skip_ws()
        if (peek() != "{") die("summary must be a JSON object")
        pos++
        skip_ws()
        if (peek() == "}") die("summary object must not be empty")
        ntop = 0
        clear_arr(top_seen)
        clear_arr(top_canon)
        clear_arr(top_str)
        while (1) {
            skip_ws()
            tk = parse_string()
            if (tk in top_seen) die("duplicate top-level key: " tk)
            top_seen[tk] = 1
            ntop++
            top_keys[ntop] = tk
            skip_ws()
            if (peek() != ":") die("expected colon after top-level key: " tk)
            pos++
            skip_ws()
            if (tk == "counts") {
                top_canon[tk] = parse_counts_obj()
            } else if (tk == "database" || tk == "direction" || tk == "operationId" || tk == "outcome" || tk == "schema" || tk == "stage" || tk == "sourceSchema" || tk == "targetSchema") {
                tv = parse_string()
                top_str[tk] = tv
                top_canon[tk] = json_escape_str(tv)
            } else if (tk == "sessionLockReleased" || tk == "zeroWriteReentry") {
                tb = parse_bool()
                top_str[tk] = tb
                top_canon[tk] = tb
            } else {
                die("forbidden unknown top-level summary key: " tk)
            }
            skip_ws()
            if (peek() == ",") {
                pos++
                continue
            }
            if (peek() == "}") {
                pos++
                break
            }
            die("expected comma or closing brace in summary object")
        }
        skip_ws()
        if (pos <= len) die("trailing garbage after JSON summary object")

        if (!("counts" in top_seen)) die("missing required key: counts")
        if (!("database" in top_seen) || top_str["database"] != exp_db) die("database mismatch")
        if (("direction" in top_seen) && top_str["direction"] != exp_dir) die("direction mismatch")
        if (!("operationId" in top_seen) || top_str["operationId"] != exp_op) die("operationId mismatch")
        if (!("outcome" in top_seen) || !(top_str["outcome"] in allowed_outcomes)) die("outcome not in approved success whitelist for " exp_dir ":" exp_stage ": " top_str["outcome"])
        if ((top_str["outcome"] in already_outcomes) && ("zeroWriteReentry" in top_seen) && top_str["zeroWriteReentry"] != "true") die("contradictory already_completed outcome with zeroWriteReentry=false")
        if ((top_str["outcome"] in batch_outcomes) && ("zeroWriteReentry" in top_seen) && top_str["zeroWriteReentry"] == "true") die("contradictory batch_completed outcome with zeroWriteReentry=true")
        if (!("schema" in top_seen) || top_str["schema"] != exp_schema) die("schema mismatch")
        if (!("sessionLockReleased" in top_seen) || top_str["sessionLockReleased"] != "true") die("sessionLockReleased must be true")
        if (!("stage" in top_seen) || top_str["stage"] != exp_stage) die("stage mismatch")
        if (("sourceSchema" in top_seen) && top_str["sourceSchema"] != exp_src) die("sourceSchema mismatch")
        if (("targetSchema" in top_seen) && top_str["targetSchema"] != exp_tgt) die("targetSchema mismatch")

        sort_keys(top_keys, ntop)
        canon = "{"
        for (i = 1; i <= ntop; i++) {
            if (i > 1) canon = canon ","
            canon = canon json_escape_str(top_keys[i]) ":" top_canon[top_keys[i]]
        }
        canon = canon "}"
        if (canon != src) die("summary is not strictly canonical compact sorted JSON")
    }
    END {
        if (lines != 1) die("missing summary line")
    }
    '
}

printf '%s\n' "$SUMMARY_LINE" | validate_canonical_summary \
    || fail_closed "canonical post-COMMIT summary failed strict RFC 8259 schema/canonical validation; termination message not written"

printf '{"schema":"kodex-migration-termination/v1","operationId":"%s","activeStepSeq":%s,"planSha256":"%s","stepName":"%s","direction":"%s","stage":"%s","bundleSha256":"%s","sqlJobName":"%s","sqlPodName":"%s","sqlPodUid":"%s","sourceSchema":"%s","targetSchema":"%s","summary":%s}\n' \
    "$OP_ID" "$STEP_SEQ" "$PLAN_SHA" "$STEP_NAME" "$STEP_DIRECTION" "$STEP_STAGE" "$STEP_BUNDLE_SHA" \
    "$JOB_NAME" "$POD_NAME" "$POD_UID" "$SOURCE_SCHEMA" "$TARGET_SCHEMA" "$SUMMARY_LINE" >"$TERM_TMP"

_term_bytes=$(wc -c <"$TERM_TMP" | tr -d ' ')
[ "$_term_bytes" -gt 0 ] && [ "$_term_bytes" -le "$MAX_TERM_BYTES" ] \
    || fail_closed "assembled termination message exceeds 2048 bytes (${_term_bytes})"

# Write termination message ONLY after verified commit summary and zero psql exit.
cat "$TERM_TMP" >"$TERM_LOG_PATH" || fail_closed "failed writing termination log at ${TERM_LOG_PATH}"
cat "$TERM_TMP"
exit "$EXIT_OK"
