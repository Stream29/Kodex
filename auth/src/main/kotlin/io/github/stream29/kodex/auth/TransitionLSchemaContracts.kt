package io.github.stream29.kodex.auth

/** Exact 34 writable business tables fenced during `L0`/`L1` on the `legacy33 -> 0.24.0` edge. */
public val TransitionLBusinessTables: List<String> = listOf(
    "tenants", "users", "agents", "agent_commits", "agent_frozen_outcomes",
    "agent_compact_receipts", "agent_acp_session_cursors", "schedules",
    "pending_events", "pg_wakeup_outbox", "scheduled_jobs",
    "projection_lane", "projection_change",
    "acp_client_configs", "cloud_admin_audit_logs", "cloud_backend_metadata",
    "cloud_browser_sessions", "cloud_device_auth", "cloud_device_tokens",
    "cloud_environment_shells", "cloud_environments", "cloud_mcp_servers",
    "cloud_oauth_attempts", "cloud_passkey_challenges", "cloud_providers",
    "cloud_system_policy", "cloud_webauthn_credentials", "email_challenges",
    "email_send_limits", "tenant_invitations", "tenant_shared_settings",
    "user_notification_hooks", "user_shared_settings", "user_web_push_subscriptions",
)

public val TransitionLBusinessTableSet: Set<String> = TransitionLBusinessTables.toSet()

/**
 * Exact PG17 `pg_get_constraintdef(k.oid, false)` string for `agent_commits.kodex_v24_row_shape_check`
 * synced verbatim with `#11701` (`scripts/maintenance/to-0-24-0/_common.sql` `kodex_v24_row_shape_check_def()`
 * and `switch.sql`, `P2-04`, 4,867 chars):
 * - All four business branches are wrapped with `(...) IS TRUE` (strict non-NULL SQL truth).
 * - Covers `CompactionPoint.Window.artifact`, `Continuation.Gemini` string fields, all 14
 *   `TokenCountDiagnostics` fields on `Log.Other.ResponsesObservation`, and positive integer
 *   `attempt` (`^[1-9][0-9]{0,9}$`) + string `message` on `Log.Other.Retry`.
 */
public const val TransitionLRowShapeCheckValidatedDef: String =
    "CHECK ((((commit_type <> 'CompactionPoint'::text) OR ((((payload ->> 'type'::text) = 'CompactionPoint.Window'::text) AND (jsonb_typeof((payload -> 'retained_items'::text)) = 'array'::text) AND (jsonb_typeof((payload -> 'active'::text)) = 'array'::text) AND (jsonb_typeof((payload -> 'window_state'::text)) = 'object'::text) AND ((payload #> '{window_state,v}'::text[]) = '1'::jsonb) AND (((payload -> 'window_state'::text) ? 'acp'::text) = false) AND (((payload ? 'artifact'::text) = false) OR (jsonb_typeof((payload -> 'artifact'::text)) = 'null'::text) OR ((jsonb_typeof((payload -> 'artifact'::text)) = 'object'::text) AND ((payload #>> '{artifact,type}'::text[]) = ANY (ARRAY['Native'::text, 'Summary'::text, 'Handoff'::text]))))) IS TRUE)) AND ((commit_type <> 'Continuation'::text) OR (((((payload ->> 'type'::text) = 'Continuation.Gemini'::text) AND (jsonb_typeof((payload -> 'interactionId'::text)) = 'string'::text) AND (jsonb_typeof((payload -> 'scope'::text)) = 'string'::text) AND (jsonb_typeof((payload -> 'historyDigest'::text)) = 'string'::text)) OR (((payload ->> 'type'::text) = 'Continuation.Invalid'::text) AND ((payload ? 'historyUpperBound'::text) = false))) IS TRUE)) AND ((commit_type <> ALL (ARRAY['Log.ProviderRequest'::text, 'Log.Other'::text])) OR ((((payload ->> 'type'::text) IS NOT NULL) AND (((payload ->> 'type'::text) <> ALL (ARRAY['Log.ProviderRequest.Response'::text, 'Log.Other.ResponsesObservation'::text])) OR ((((payload #>> '{diagnostics,responses,outcome}'::text[]) IS NULL) OR ((payload #>> '{diagnostics,responses,outcome}'::text[]) <> ALL (ARRAY['DispatchPending'::text, 'OutcomeUnconfirmed'::text, 'TransientFailure'::text, 'Gemini:DispatchPending'::text, 'Gemini:TransientFailure'::text, 'Gemini:OutcomeUnconfirmed'::text]))) AND (((payload #>> '{diagnostics,responses,reason}'::text[]) IS NULL) OR ((starts_with((payload #>> '{diagnostics,responses,reason}'::text[]), 'D2:'::text) = false) AND ((payload #>> '{diagnostics,responses,reason}'::text[]) <> ALL (ARRAY['Gemini:store=false'::text, 'Gemini:store=true'::text])))) AND (((payload ->> 'type'::text) <> 'Log.Other.ResponsesObservation'::text) OR ((jsonb_typeof((payload -> 'diagnostics'::text)) = 'object'::text) AND ((((payload #> '{diagnostics,responses}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,responses}'::text[])) = 'object'::text)) OR (((payload #> '{diagnostics,turn_id}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,turn_id}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,window_id}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,window_id}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,requested_model}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,requested_model}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,requested_reasoning_effort}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,requested_reasoning_effort}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,requested_service_tier}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,requested_service_tier}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,response_id}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,response_id}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,request_id}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,request_id}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,model}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,model}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,service_tier}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,service_tier}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,turn_state_sent}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,turn_state_sent}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,turn_state_received}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,turn_state_received}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,turn_state_adopted}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,turn_state_adopted}'::text[])) <> 'null'::text)) OR (((payload #> '{diagnostics,reasoning_removals}'::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> '{diagnostics,reasoning_removals}'::text[])) <> 'null'::text)))))))) IS TRUE)) AND ((commit_type <> 'Log.Other'::text) OR ((((payload ->> 'type'::text) IS NOT NULL) AND (((payload ->> 'type'::text) <> 'Log.Other.Retry'::text) OR ((jsonb_typeof((payload -> 'attempt'::text)) = 'number'::text) AND ((payload ->> 'attempt'::text) ~ '^[1-9][0-9]{0,9}$'::text) AND (jsonb_typeof((payload -> 'message'::text)) = 'string'::text) AND ((payload ? 'recovery_scope'::text) = false)))) IS TRUE))))"

/** Exact PG17 deparsed string for `L0` (`NOT VALID`) state. */
public const val TransitionLRowShapeCheckNotValidDef: String = "$TransitionLRowShapeCheckValidatedDef NOT VALID"

/**
 * Exact PG17 `pg_get_constraintdef(k.oid, false)` string for `projection_change.projection_change_position_check`
 * (`P1-E`): `position` is a PostgreSQL `COL_NAME_KEYWORD`, so `ruleutils.c` `quote_identifier("position")`
 * deparses `CHECK (position >= 1)` as `CHECK (("position" >= 1))` (synced 1:1 with `_capture.sql` and
 * `ProjectionTableContracts.kt`).
 */
public const val ProjectionChangePositionCheckDef: String = "CHECK ((\"position\" >= 1))"

/**
 * Exact ordered non-null column contract for staging table `kodex_v24_commit_patch` (`P2-A`),
 * including conversion-time certified `source_revert_clock` (synced 1:1 with `expand.sql`,
 * `_capture.sql`, `_eval.sql`, `clean.sql`, and `SchemaTransitionLValidator.kt`).
 */
public val TransitionCommitPatchExpectedColumns: List<Pair<String, String>> = listOf(
    "commit_id" to "bigint",
    "agent_id" to "integer",
    "commit_index" to "bigint",
    "part_index" to "integer",
    "commit_type" to "text",
    "rewrite_kind" to "text",
    "old_payload" to "jsonb",
    "new_payload" to "jsonb",
    "old_payload_sha256" to "text",
    "new_payload_sha256" to "text",
    "old_is_public" to "boolean",
    "new_is_public" to "boolean",
    "source_revert_clock" to "bigint",
)

/** Exact legacy handoff version set for the `legacy33 -> 0.24.0` edge (`P1-04` / `P1-07`). */
public val TransitionExpectedFenceOldVersions: Set<String> = setOf("0.23.9", "0.23.10", "0.23.11")

/** Exact default target allowed version set for the `legacy33 -> 0.24.0` edge (`P1-04` / `P1-07`). */
public val TransitionExpectedFenceAllowedVersions: Set<String> = setOf("0.24.0")

private val CanonicalSemverRegex: Regex = Regex("""^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$""")

/**
 * SQL grammar special expressions and non-catalog SQL type aliases that PostgreSQL 17 rejects
 * (or fails to map via `pg_catalog.pg_type`) when schema-qualified with `pg_catalog.` (`N1` / `P1-01`).
 */
private val IllegalPgCatalogQualifiedNames: Set<String> = setOf(
    "bigint", "smallint", "integer", "int", "boolean", "varchar", "double", "real",
    "character", "decimal", "timestamp", "timestamptz",
    "current_user", "session_user", "current_role", "user", "current_catalog",
    "current_date", "current_time", "current_timestamp", "localtime", "localtimestamp",
    "coalesce", "nullif", "greatest", "least", "extract", "trim", "position", "substring", "overlay",
)

private val PgCatalogQualifierRegex: Regex = Regex("""\bpg_catalog\.([A-Za-z_][A-Za-z0-9_]*)(\s*\()?""", RegexOption.IGNORE_CASE)
private val ArrayAggDistinctOrderByRegex: Regex = Regex("""\barray_agg\s*\(\s*DISTINCT\b[\s\S]{0,240}?\bORDER\s+BY\b""", RegexOption.IGNORE_CASE)

/**
 * Scans SQL text (or Kotlin source containing embedded SQL) for illegal `pg_catalog.`-qualified
 * type aliases (e.g. `::pg_catalog.bigint`, `::pg_catalog.integer`) and SQL grammar special
 * expressions (e.g. `pg_catalog.session_user`, `pg_catalog.coalesce`), returning offending tokens.
 */
public fun findIllegalPgCatalogQualifiers(sqlText: String): List<String> = buildList {
    for (match in PgCatalogQualifierRegex.findAll(sqlText)) {
        val token = match.groupValues[1].lowercase()
        val hasParen = match.groupValues[2].isNotEmpty()
        if (token in IllegalPgCatalogQualifiedNames) {
            add("pg_catalog.${match.groupValues[1]}")
        } else if (token == "current_schema" && !hasParen) {
            add("pg_catalog.${match.groupValues[1]}")
        }
    }
}

/**
 * Detects `array_agg(DISTINCT ... ORDER BY ...)` aggregates that fail PostgreSQL analysis whenever
 * `ORDER BY` expressions do not appear verbatim in the `DISTINCT` argument list (`P1-A`).
 */
public fun findArrayAggDistinctOrderBy(sqlText: String): List<String> =
    ArrayAggDistinctOrderByRegex.findAll(sqlText)
        .map { it.value.replace(Regex("\\s+"), " ").trim() }
        .toList()

/**
 * Canonical whitespace normalization shared between `switch.sql` Step 11
 * (`btrim(regexp_replace(replace(p.prosrc, E'\r\n', E'\n'), '[[:space:]]+', ' ', 'g'))`) and
 * Kotlin startup verification (`P1-B`): collapses CRLF and all whitespace runs (including leading
 * and trailing newlines) into single ASCII spaces BEFORE trimming outer spaces.
 */
public fun normalizeFenceFunctionProsrc(prosrc: String): String =
    prosrc.replace("\r\n", "\n").replace(Regex("\\s+"), " ").trim()

private val FenceBodyRegex: Regex = Regex(
    """^DECLARE v_ver TEXT; BEGIN IF session_user = '((?:[^']|'')+)' THEN """ +
        """IF TG_OP = 'DELETE' THEN RETURN OLD; END IF; RETURN NEW; END IF; """ +
        """v_ver := nullif\(pg_catalog\.current_setting\('([^']+)', true\), ''\); """ +
        """IF v_ver = ANY \('\{([^}]+)\}'::(?:pg_catalog\.)?text\[\]\) THEN """ +
        """RAISE EXCEPTION 'Storage handoff required' USING ERRCODE = '([^']+)'; """ +
        """ELSIF v_ver = ANY \('\{([^}]+)\}'::(?:pg_catalog\.)?text\[\]\) THEN """ +
        """IF TG_OP = 'DELETE' THEN RETURN OLD; END IF; RETURN NEW; """ +
        """ELSE RAISE EXCEPTION 'Unsupported or missing kodex\.app_version' USING ERRCODE = '([^']+)'; """ +
        """END IF; END;$""",
    RegexOption.IGNORE_CASE,
)

public data class FenceFunctionBodyFacts(
    public val maintenanceUser: String,
    public val oldVersions: Set<String>,
    public val allowedVersions: Set<String>,
)

public enum class TransitionLR8ViewKind {
    AppCommits,
    AppPreview,
    RoCommits,
    RoPreview,
}

/**
 * Classifies `agent_commits.kodex_v24_row_shape_check` (`convalidated`, `pg_get_constraintdef`)
 * strictly into `"L0"` or `"L1"`, rejecting any drifted or legacy pre-P2-04 definition.
 */
public fun evaluateTransitionLRowShapeCheckDef(
    convalidated: Boolean,
    deparsedConstraintDef: String?,
): String = when {
    !convalidated && deparsedConstraintDef == TransitionLRowShapeCheckNotValidDef -> "L0"
    convalidated && deparsedConstraintDef == TransitionLRowShapeCheckValidatedDef -> "L1"
    else -> error(
        "Transition L0/L1 agent_commits.kodex_v24_row_shape_check definition mismatch " +
            "(convalidated=$convalidated).",
    )
}

/**
 * Pure structural/semantic verifier for the installed `kodex_v24_fence_write*` PL/pgSQL trigger body
 * (`switch.sql:1062-1080`). Enforces exact full-body structure, valid SQL `session_user` (never
 * illegal `pg_catalog.session_user`), exact GUC name, and EXACT closed-set equality on both
 * [expectedOldVersions] (default `{"0.23.9", "0.23.10", "0.23.11"}`) and [expectedAllowedVersions] (default
 * `{requiredAllowedVersion}` i.e. `{"0.24.0"}`), rejecting any extra or missing version (`P1-04`/`P1-07`).
 */
public fun parseAndVerifyFenceFunctionBody(
    prosrc: String,
    requiredAllowedVersion: String,
    expectedOldVersions: Set<String> = TransitionExpectedFenceOldVersions,
    expectedAllowedVersions: Set<String> = setOf(requiredAllowedVersion),
): FenceFunctionBodyFacts {
    check(CanonicalSemverRegex.matches(requiredAllowedVersion)) {
        "Transition L0/L1 requiredAllowedVersion '$requiredAllowedVersion' is not canonical semver."
    }
    check(expectedOldVersions.isNotEmpty() && expectedOldVersions.all { CanonicalSemverRegex.matches(it) }) {
        "Transition L0/L1 expectedOldVersions $expectedOldVersions must be non-empty canonical semver."
    }
    check(
        expectedAllowedVersions.isNotEmpty() &&
            expectedAllowedVersions.all { CanonicalSemverRegex.matches(it) } &&
            requiredAllowedVersion in expectedAllowedVersions,
    ) {
        "Transition L0/L1 expectedAllowedVersions $expectedAllowedVersions must be canonical semver containing '$requiredAllowedVersion'."
    }
    check((expectedOldVersions intersect expectedAllowedVersions).isEmpty()) {
        "Transition L0/L1 expected old ($expectedOldVersions) and allowed ($expectedAllowedVersions) version sets overlap."
    }

    val normalized = normalizeFenceFunctionProsrc(prosrc)
    val match = FenceBodyRegex.matchEntire(normalized)
        ?: error("Transition L0/L1 kodex_v24_fence_write function body does not match the signed fence contract.")
    val maintUser = match.groupValues[1].replace("''", "'")
    val gucName = match.groupValues[2]
    val oldRaw = match.groupValues[3]
    val handoffErrcode = match.groupValues[4]
    val allowedRaw = match.groupValues[5]
    val rejectErrcode = match.groupValues[6]

    check(maintUser.isNotBlank() && '\u0000' !in maintUser) {
        "Transition L0/L1 fence function has blank or invalid maintenance role."
    }
    check(gucName == "kodex.app_version") {
        "Transition L0/L1 fence function reads unexpected GUC '$gucName' (expected 'kodex.app_version')."
    }
    check(handoffErrcode == "KD426") {
        "Transition L0/L1 fence function uses unexpected handoff ERRCODE '$handoffErrcode' (expected 'KD426')."
    }
    check(rejectErrcode == "42501") {
        "Transition L0/L1 fence function uses unexpected fallback ERRCODE '$rejectErrcode' (expected '42501')."
    }

    fun parseVersionArray(raw: String, label: String): Set<String> {
        val parts = raw.split(',').map(String::trim)
        check(parts.isNotEmpty() && parts.all { CanonicalSemverRegex.matches(it) }) {
            "Transition L0/L1 fence function $label version set is invalid: '$raw'."
        }
        val unique = parts.toSet()
        check(unique.size == parts.size) {
            "Transition L0/L1 fence function $label version set contains duplicates: '$raw'."
        }
        return unique
    }

    val oldVersions = parseVersionArray(oldRaw, "old")
    val allowedVersions = parseVersionArray(allowedRaw, "allowed")
    check(oldVersions == expectedOldVersions) {
        "Transition L0/L1 fence function old-version set $oldVersions must equal exact edge set $expectedOldVersions."
    }
    check(allowedVersions == expectedAllowedVersions) {
        "Transition L0/L1 fence function allowed-version set $allowedVersions must equal exact edge set $expectedAllowedVersions."
    }
    check((oldVersions intersect allowedVersions).isEmpty()) {
        "Transition L0/L1 fence function old ($oldVersions) and allowed ($allowedVersions) version sets overlap."
    }
    return FenceFunctionBodyFacts(
        maintenanceUser = maintUser,
        oldVersions = oldVersions,
        allowedVersions = allowedVersions,
    )
}

/**
 * Pure decision model mirroring `_common.sql` `kodex_v24_verify_patch_authorized_diff` (`P2-A`)
 * for `CompactionPoint.Window` `window_state.privateBinding` stripping vs preservation under a
 * conversion-time certified `(agentId, sourceRevertClock)` pair (independent of any later O-phase
 * `agents.revert_clock` advancement).
 *
 * Returns `null` when the transition is authorized, or a non-null error code otherwise.
 */
public fun verifyCompactionWindowPrivateBindingTransition(
    certifiedAgentId: Int,
    certifiedSourceRevertClock: Long,
    oldHasPrivateBinding: Boolean,
    oldPrivateBindingIsObject: Boolean,
    oldPrivateBindingIsNull: Boolean,
    oldPrivateBindingAgentId: Int?,
    oldPrivateBindingRevertClock: Long?,
    newHasPrivateBinding: Boolean,
    newPrivateBindingMatchesOldVerbatim: Boolean,
): String? {
    if (certifiedAgentId < 0 || certifiedSourceRevertClock < 0L) {
        return "compaction_window_missing_binding_evidence"
    }
    if (!oldHasPrivateBinding || oldPrivateBindingIsNull) {
        return if (oldHasPrivateBinding == newHasPrivateBinding && newPrivateBindingMatchesOldVerbatim) {
            null
        } else {
            "compaction_window_state_unauthorized_mutation"
        }
    }
    if (!oldPrivateBindingIsObject) {
        return "compaction_window_state_private_binding_malformed"
    }
    val matchesCertifiedDomain =
        oldPrivateBindingAgentId == certifiedAgentId &&
            oldPrivateBindingRevertClock == certifiedSourceRevertClock
    return if (matchesCertifiedDomain) {
        if (newHasPrivateBinding && newPrivateBindingMatchesOldVerbatim) {
            null
        } else {
            "compaction_window_state_valid_private_binding_deleted"
        }
    } else {
        if (!newHasPrivateBinding) {
            null
        } else {
            "compaction_window_state_stale_private_binding_mismatch"
        }
    }
}

private const val PreviewRedactionPatternLiteral: String =
    "'data:image/[^;\"''[:space:]]+;base64,[A-Za-z0-9+/=]+'"
private const val PreviewRedactionReplacementLiteral: String = "'[data:image redacted]'"

/** Collapses SQL whitespace strictly outside single-quoted literals and double-quoted identifiers. */
private fun normalizeSqlWhitespaceOutsideQuotes(sql: String): String {
    val input = sql.replace("\r\n", "\n").trim()
    val out = StringBuilder(input.length)
    var inSingle = false
    var inDouble = false
    var pendingSpace = false
    var i = 0
    while (i < input.length) {
        val ch = input[i]
        if (inSingle) {
            out.append(ch)
            if (ch == '\'') {
                if (i + 1 < input.length && input[i + 1] == '\'') {
                    out.append('\'')
                    i += 2
                    continue
                }
                inSingle = false
            }
            i++
            continue
        }
        if (inDouble) {
            out.append(ch)
            if (ch == '"') {
                if (i + 1 < input.length && input[i + 1] == '"') {
                    out.append('"')
                    i += 2
                    continue
                }
                inDouble = false
            }
            i++
            continue
        }
        when {
            ch.isWhitespace() -> pendingSpace = out.isNotEmpty()
            ch == '\'' -> {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                inSingle = true
                out.append(ch)
            }
            ch == '"' -> {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                inDouble = true
                out.append(ch)
            }
            else -> {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append(ch)
            }
        }
        i++
    }
    check(!inSingle && !inDouble) { "Unterminated SQL quote in view definition." }
    return out.toString().removeSuffix(";").trim()
}

private fun hasBalancedSqlParentheses(sql: String): Boolean {
    var depth = 0
    var inSingle = false
    var inDouble = false
    var i = 0
    while (i < sql.length) {
        val ch = sql[i]
        if (inSingle) {
            if (ch == '\'') {
                if (i + 1 < sql.length && sql[i + 1] == '\'') {
                    i += 2
                    continue
                }
                inSingle = false
            }
            i++
            continue
        }
        if (inDouble) {
            if (ch == '"') {
                if (i + 1 < sql.length && sql[i + 1] == '"') {
                    i += 2
                    continue
                }
                inDouble = false
            }
            i++
            continue
        }
        when (ch) {
            '\'' -> inSingle = true
            '"' -> inDouble = true
            '(' -> depth++
            ')' -> {
                depth--
                if (depth < 0) return false
            }
        }
        i++
    }
    return depth == 0 && !inSingle && !inDouble
}

private fun optParen(expr: String): String = """(?:$expr|\(\s*$expr\s*\))"""

private fun optParen2(expr: String): String = optParen(optParen(expr))

/**
 * Pure anchored (`^...$`) full-structure verifier for the four R8 logical views
 * (`pg_get_viewdef(oid, false)` deparsed under `search_path = pg_catalog, pg_temp`), shared by
 * both startup transition validation (`SchemaTransitionLValidator`) and read-only SQL runtime
 * admission (`PostgresAgentSql`) (`P1-07`).
 *
 * Enforces exact projection list and order, exact 2-branch `CASE` structure and branch ordering
 * (`WHEN p.commit_id IS NULL` -> `WHEN <exact pre-image AND conjunction>` -> `ELSE <logical>.kodex_v24_patch_mismatch()`),
 * exact `FROM ... LEFT JOIN ... CROSS JOIN (SELECT 1) read_only`, exact single/dual `WHERE`
 * publicity filters without extra `OR`/`AND` predicates, and exact preview redaction regex + `1200`
 * truncation. Any prepended/extra `WHEN` branch, weakened predicate, tampered redaction pattern,
 * or trailing expression is unconditionally rejected.
 */
public fun verifyTransitionLR8ViewDefinition(
    kind: TransitionLR8ViewKind,
    rawViewDef: String,
    physicalSchemaSqlIdent: String,
    logicalSchemaSqlIdent: String,
) {
    check(physicalSchemaSqlIdent.isNotBlank() && logicalSchemaSqlIdent.isNotBlank()) {
        "Transition L0/L1 R8 view $kind requires non-blank physical and logical schema identifiers."
    }
    check(physicalSchemaSqlIdent != logicalSchemaSqlIdent) {
        "Transition L0/L1 R8 view $kind logical schema must differ from physical schema '$physicalSchemaSqlIdent'."
    }
    val def = normalizeSqlWhitespaceOutsideQuotes(rawViewDef)
    check(def.isNotEmpty() && hasBalancedSqlParentheses(def)) {
        "Transition L0/L1 R8 view $kind definition is empty or has unbalanced parentheses."
    }
    val phys = Regex.escape(physicalSchemaSqlIdent)
    val logical = Regex.escape(logicalSchemaSqlIdent)

    val textType = """(?:pg_catalog\.)?text"""
    val nameType = """(?:pg_catalog\.)?name"""
    val optTextCast = """(?:::$textType)?"""
    val optNameCast = """(?:::$nameType)?"""
    val readOnlyCrossJoin =
        """CROSS JOIN \(\s*SELECT 1(?:\s+AS\s+"?\?column\?"?)?\s*\) (?:AS )?read_only"""

    fun buildCommitsInnerSelect(includeRoPublicityPredicates: Boolean, includeInnerWhere: Boolean): String {
        val cPayloadText = """(?:c\.payload|\(\s*c\.payload\s*\))::$textType"""
        val sha256Expr =
            """(?:pg_catalog\.)?encode\(\s*(?:pg_catalog\.)?sha256\(\s*(?:pg_catalog\.)?convert_to\(\s*$cPayloadText,\s*'UTF8'$optNameCast\s*\)\s*\),\s*'hex'$optTextCast\s*\)"""
        val predicates = buildList {
            add(optParen("""p\.agent_id = c\.agent_id"""))
            add(optParen("""p\.commit_index = c\.commit_index"""))
            add(optParen("""p\.part_index = c\.part_index"""))
            add(optParen("""p\.commit_type = c\.commit_type"""))
            add(optParen("""p\.old_payload = c\.payload"""))
            if (includeRoPublicityPredicates) {
                add(optParen("""p\.old_is_public IS TRUE"""))
                add(optParen("""p\.new_is_public IS TRUE"""))
            } else {
                add(optParen("""p\.old_is_public = p\.new_is_public"""))
            }
            add(optParen("""p\.old_payload_sha256 = $sha256Expr"""))
        }.joinToString(" AND ")
        val leftJoin =
            """$phys\.agent_commits (?:AS )?c LEFT JOIN $phys\.kodex_v24_commit_patch (?:AS )?p ON ${optParen2("""p\.commit_id = c\.id""")}"""
        val fromClause =
            """FROM (?:$leftJoin $readOnlyCrossJoin|\(\s*$leftJoin\s*\) $readOnlyCrossJoin|\(\s*\(\s*$leftJoin\s*\) $readOnlyCrossJoin\s*\)|\(\s*$leftJoin $readOnlyCrossJoin\s*\))"""
        val whereClause = if (includeInnerWhere) {
            """ WHERE ${optParen("""$phys\.is_public_agent_commit\(\s*c\.commit_type,\s*c\.payload\s*\)""")}"""
        } else {
            ""
        }
        return """SELECT c\.id, c\.agent_id, c\.commit_index, c\.part_index, c\.commit_type, c\.created_at, """ +
            """CASE WHEN ${optParen("""p\.commit_id IS NULL""")} THEN c\.payload """ +
            """WHEN ${optParen2(predicates)} THEN p\.new_payload """ +
            """ELSE $logical\.kodex_v24_patch_mismatch\(\) END AS payload, """ +
            """c\.source_event_id $fromClause$whereClause"""
    }

    val fullPattern = when (kind) {
        TransitionLR8ViewKind.AppCommits -> Regex(
            """^${buildCommitsInnerSelect(includeRoPublicityPredicates = false, includeInnerWhere = false)}$""",
        )
        TransitionLR8ViewKind.RoCommits -> {
            // PG17 pg_get_viewdef(oid, false) omits the single-RTE outer qualifier `v.` in both SELECT and WHERE.
            val vPrefix = """(?:v\.)?"""
            Regex(
                """^SELECT ${vPrefix}id, ${vPrefix}agent_id, ${vPrefix}commit_index, ${vPrefix}part_index, ${vPrefix}commit_type, ${vPrefix}created_at, ${vPrefix}payload, ${vPrefix}source_event_id """ +
                    """FROM \(\s*${buildCommitsInnerSelect(includeRoPublicityPredicates = true, includeInnerWhere = true)}\s*\) (?:AS )?v """ +
                    """WHERE ${optParen("""$phys\.is_public_agent_commit\(\s*${vPrefix}commit_type,\s*${vPrefix}payload\s*\)""")}$""",
            )
        }
        TransitionLR8ViewKind.AppPreview, TransitionLR8ViewKind.RoPreview -> {
            check("kodex_v24_commit_patch" !in def) {
                "Transition L0/L1 R8 view $kind must not reference kodex_v24_commit_patch directly."
            }
            val colPrefix = """(?:agent_commits\.)?"""
            val payloadText = """(?:${colPrefix}payload|\(\s*${colPrefix}payload\s*\))::$textType"""
            val redactionPat = Regex.escape(PreviewRedactionPatternLiteral)
            val redactionRep = Regex.escape(PreviewRedactionReplacementLiteral)
            val fromPreview =
                """FROM (?:$logical\.agent_commits $readOnlyCrossJoin|\(\s*$logical\.agent_commits $readOnlyCrossJoin\s*\))"""
            Regex(
                """^SELECT ${colPrefix}agent_id, ${colPrefix}commit_index, ${colPrefix}part_index, """ +
                    """${colPrefix}commit_type, ${colPrefix}created_at, """ +
                    """(?:pg_catalog\.)?octet_length\(\s*$payloadText\s*\) AS payload_bytes, """ +
                    """(?:pg_catalog\.)?"?left"?\(\s*(?:pg_catalog\.)?regexp_replace\(\s*$payloadText,\s*""" +
                    """$redactionPat$optTextCast,\s*$redactionRep$optTextCast,\s*'gi'$optTextCast\s*\),\s*1200\s*\) AS preview """ +
                    """$fromPreview """ +
                    """WHERE ${optParen("""$phys\.is_public_agent_commit\(\s*${colPrefix}commit_type,\s*${colPrefix}payload\s*\)""")}$""",
            )
        }
    }

    check(fullPattern.matches(def)) {
        "Transition L0/L1 R8 view $kind failed full structural definition contract check."
    }
}

/**
 * Allows ONLY the exact structural differences intentionally present between target `F` and signed
 * `L0`/`L1`: legacy33 `schema_version`, `agent_commits.kodex_v24_row_shape_check` (+1 CHECK count),
 * and unexpected `kodex_v24_fence_write` triggers strictly on the 34 business tables.
 */
public fun isExpectedTransitionLDiffFields(
    objectType: String,
    objectName: String,
    field: String,
    expected: String,
    actual: String,
): Boolean {
    if (objectName == "schema_version" || objectName.startsWith("schema_version.")) {
        return objectType in setOf("table", "column", "constraint", "index", "closed_constraint_counts")
    }
    if (objectType == "constraint" &&
        objectName == "agent_commits.kodex_v24_row_shape_check" &&
        field == "unexpected"
    ) {
        return true
    }
    if (objectType == "closed_constraint_counts" &&
        objectName == "agent_commits" &&
        field == "count_c"
    ) {
        val exp = expected.toIntOrNull()
        val act = actual.toIntOrNull()
        return exp != null && act != null && act == exp + 1
    }
    if (objectType == "trigger" &&
        field == "unexpected" &&
        objectName.endsWith(".kodex_v24_fence_write")
    ) {
        val tableName = objectName.removeSuffix(".kodex_v24_fence_write")
        return tableName in TransitionLBusinessTableSet
    }
    return false
}

/**
 * Allows ONLY the exact R2b `L0`/`L1` physical ACL deltas against the full target `F` PG54 ACL
 * matrix (revoked physical bypass for RO/non-owner writer + minimal non-grantable `r8RoOwner`
 * read grants). Every `PUBLIC`, `WITH GRANT OPTION`, `default_acl`, private table, sequence,
 * extra grantee, or missing writer CRUD privilege diff is NEVER exempted.
 */
public fun isExpectedTransitionLAclDiffFields(
    objectType: String,
    objectName: String,
    field: String,
    expected: String,
    actual: String,
    writerRoleName: String,
    r8RoOwnerName: String,
): Boolean {
    if (objectType == "reader_role[default]" || objectType == "reader_role[custom]") {
        if (field == "table_privileges" && expected == "SELECT" && actual == "none") {
            return objectName.endsWith(":agent_commits") ||
                objectName.endsWith(":agent_timeline_preview_view")
        }
        if (field == "function_privileges" && expected == "EXECUTE" && actual == "none") {
            return objectName.endsWith(":agent_history_position(target integer, through_index bigint)") ||
                objectName.endsWith(":agent_history_frontier(target integer, through_index bigint)")
        }
        return false
    }
    if (objectType == "writer_role") {
        if (field == "table_privileges" &&
            expected == "SELECT" &&
            actual == "none" &&
            objectName == "$writerRoleName:agent_timeline_preview_view"
        ) {
            return true
        }
        if (field == "function_privileges" &&
            actual == "none" &&
            (
                objectName == "$writerRoleName:agent_history_position(target integer, through_index bigint)" ||
                    objectName == "$writerRoleName:agent_history_frontier(target integer, through_index bigint)"
                )
        ) {
            return true
        }
        return false
    }
    if (objectType == "acl_closure" && r8RoOwnerName.isNotBlank()) {
        if (field == "public_relation_grantee" &&
            (objectName == "agents" || objectName == "agent_commits") &&
            actual == "$r8RoOwnerName:SELECT"
        ) {
            return true
        }
        if (field == "function_grantee" &&
            (
                objectName == "agent_sql_owner_token(owner_id text)" ||
                    objectName == "is_public_agent_commit(k text, j jsonb)"
                ) &&
            actual == "$r8RoOwnerName:EXECUTE"
        ) {
            return true
        }
    }
    return false
}
