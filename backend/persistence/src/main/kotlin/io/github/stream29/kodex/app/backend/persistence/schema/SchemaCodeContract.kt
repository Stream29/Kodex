package io.github.stream29.kodex.app.backend.persistence.schema

/**
 * Hand-written expected contract for PostgreSQL code objects (R5 §2.1 / M4 hard-cut, decoupled from
 * concrete schema version coordinates per DBXYZ §3 / §6).
 *
 * Scope:
 * - Functions, historical/extended normalized `prosrc` SHA-256 allowlists, and `search_path` config rules.
 * - Triggers (user triggers, retired legacy catalog/subagent triggers, and FK internal trigger state).
 * - Read-only views (ordered columns, non-updatability, `reloptions`, and positive/negative definition checks).
 * - Table RLS/FORCE RLS flags, inheritance prohibition, retired projection relations, and the closed 9-policy set.
 * - Controlled deparsing `search_path` scope declarations (non-ACL).
 *
 * Explicit exclusions:
 * - Does not declare or duplicate `CatalogProjection`.
 * - Does not declare ACLs, role privileges, `PUBLIC` / `ro_role` / `app_role` grants, or `aclexplode` rules.
 * - Expectations are hand-written from the finalized kanban contracts and delivered fresh-DDL specs,
 *   never parsed or generated from SQL/DDL files.
 * - Pending PG17 runtime observations are represented explicitly rather than guessed or weakened.
 *
 * Source references:
 * - PG54 Stage 1: `kanban/done/2026-12-28-postgres-schema-validation-and-evolution-model.md` (L18-L35, L62)
 * - R5 §2.1 / M4: `kanban/active/2026-12-31-state-driven-agent-projection-and-push-dataflow.md`
 * - DBXYZ §3 / §6: `kanban/active/2026-12-31-bind-db-schema-version-to-app-semver.md`
 * - Delivered specs: `#11669:490` (`kodex-fresh-core-code.sql`), `#11591:2887` (`kodex-fresh-projection.sql`)
 */
internal object SchemaCodeContract {

    /**
     * Controlled `search_path` scopes required when deparsing expressions or running verification SQL.
     *
     * Every scope switch must be restored in `try/finally`, attaching any restore failure via
     * `addSuppressed` so the primary exception is never masked (kanban L18-L21).
     */
    internal enum class DeparseSearchPathScope {
        /** Built-in expressions (defaults, plain CHECKs, index predicates, expression keys): `pg_catalog, pg_temp`. */
        PG_CATALOG_THEN_TEMP,

        /**
         * Expressions referencing objects in the target schema (e.g. `agent_commits_pending_public_check`,
         * views, `cloud-v29-isolation.sql`): `<pgFormattedSchema>, pg_catalog, pg_temp`.
         */
        TARGET_SCHEMA_THEN_PG_CATALOG_THEN_TEMP,
    }

    /**
     * Expected `pg_proc.proconfig` `search_path` entry shape.
     *
     * `pgFormattedSchema` must follow PostgreSQL `pg_catalog.quote_ident(schema)` / `format('%I', schema)`
     * semantics (simple lowercase names like `public` remain unquoted; mixed-case or special names are
     * double-quoted). Do not pass an unconditionally double-quoted identifier.
     */
    internal sealed interface SearchPathConfigSpec {
        fun render(pgFormattedSchema: String): String

        data object PgCatalogOnly : SearchPathConfigSpec {
            override fun render(pgFormattedSchema: String): String = "search_path=pg_catalog"
        }

        data object PgCatalogThenTemp : SearchPathConfigSpec {
            override fun render(pgFormattedSchema: String): String = "search_path=pg_catalog, pg_temp"
        }

        data object TargetSchemaThenPgCatalogThenTemp : SearchPathConfigSpec {
            override fun render(pgFormattedSchema: String): String =
                "search_path=$pgFormattedSchema, pg_catalog, pg_temp"
        }

        data object TargetSchemaThenTemp : SearchPathConfigSpec {
            override fun render(pgFormattedSchema: String): String =
                "search_path=$pgFormattedSchema, pg_temp"
        }

        data object PgCatalogThenTargetSchemaThenTemp : SearchPathConfigSpec {
            override fun render(pgFormattedSchema: String): String =
                "search_path=pg_catalog, $pgFormattedSchema, pg_temp"
        }
    }

    /** How `pg_proc.proconfig` is validated for a function. */
    internal sealed interface ProconfigExpectation {
        /** Exact single-entry `proconfig` matching one of the allowed canonical `search_path` specs. */
        data class ExactSingleSearchPathOneOf(
            val allowed: List<SearchPathConfigSpec>,
            val pendingPg17Confirmation: Boolean = false,
            val note: String? = null,
        ) : ProconfigExpectation

        /**
         * Preserves RS16 (`storage-evolution.md:5`, kanban L32): requires at least one `search_path=...`
         * entry in `proconfig` without locking the exact historical value captured by `FROM CURRENT`.
         */
        data class ContainsSearchPathEntry(val note: String) : ProconfigExpectation
    }

    /** How `pg_proc.proowner` is validated for a function (`#3788:37013`). */
    internal sealed interface FunctionOwnerExpectation {
        /**
         * Hard startup equality matching `pg_class.relowner` of [relationName].
         * Retained ONLY for the 4 v29 functions (`users.relowner`, `cloud-v29-verify.sql:72`).
         */
        data class MatchesRelationOwner(val relationName: String) : FunctionOwnerExpectation

        /**
         * Per-object ownership evaluated strictly against this function's own `pg_proc.proowner`
         * OID via `pg_has_role(roleOid, proowner, 'USAGE')` in the ACL matrix (`#3788:37013`).
         *
         * Does NOT add a startup `proowner == relowner` equality. [coCreatedReferenceRelation],
         * when non-null, is provenance diagnostic metadata only — never a startup rejection
         * equality, reverse role check, or privilege substitute.
         */
        data class PerObjectAclOwner(
            val coCreatedReferenceRelation: String?,
            val provenanceNote: String,
        ) : FunctionOwnerExpectation {
            init {
                require(coCreatedReferenceRelation == null || coCreatedReferenceRelation.isNotBlank()) {
                    "coCreatedReferenceRelation must be null or non-blank."
                }
                require(provenanceNote.isNotBlank()) {
                    "provenanceNote must not be blank."
                }
            }
        }
    }

    /**
     * How `sha256(convert_to(replace(prosrc, E'\r\n', E'\n'), 'UTF8'))` (lowercase hex) is validated.
     */
    internal sealed interface FunctionBodyHashPolicy {
        /** Normalized UTF-8 `prosrc` SHA-256 hex digest must be in [allowedHexDigests]. */
        data class ExactOneOf(
            val allowedHexDigests: Set<String>,
            val note: String? = null,
        ) : FunctionBodyHashPolicy

        /** Explicitly unpinned by design contract (e.g. RS16 or v12/fresh schema compatibility). */
        data class UnpinnedByContract(val reason: String) : FunctionBodyHashPolicy

        /**
         * Not yet verified on isolated PG17 and never derived by parsing SQL/DDL files.
         * Callers must treat this as an explicit pending item before enabling hash rejection.
         */
        data class PendingPg17Observation(val reason: String) : FunctionBodyHashPolicy
    }

    /** Expected `pg_proc` metadata for a managed function (excluding ACL / `proacl`). */
    internal data class FunctionContract(
        val name: String,
        /** `pg_get_function_identity_arguments(oid)` expected shape (names + types, no defaults). */
        val identityArguments: String,
        /** `pg_get_function_arguments(oid)` expected exact text (includes defaults). */
        val fullArguments: String,
        /** `pg_get_function_result(oid)` expected exact text when verified, or null if only [returnType] is pinned. */
        val resultSignature: String?,
        /** `pg_type.typname` / canonical type name for `pg_proc.prorettype`. */
        val returnType: String,
        val returnsSet: Boolean,
        val language: String,
        val kind: Char,
        val volatility: Char,
        val parallel: Char,
        val securityDefiner: Boolean,
        val leakproof: Boolean,
        val strict: Boolean,
        val requireNullSqlBody: Boolean,
        val ownerExpectation: FunctionOwnerExpectation,
        val proconfigExpectation: ProconfigExpectation,
        val bodyHashPolicy: FunctionBodyHashPolicy,
        val optional: Boolean = false,
        val sourceNote: String,
    )

    internal enum class TriggerTiming {
        BEFORE,
        AFTER,
    }

    internal enum class TriggerLevel {
        ROW,
        STATEMENT,
    }

    internal enum class TriggerEvent {
        INSERT,
        DELETE,
        UPDATE,
        TRUNCATE,
    }

    /** How `pg_trigger.tgqual` (`WHEN (...)` condition) is validated. */
    internal sealed interface TriggerWhenClauseExpectation {
        data object None : TriggerWhenClauseExpectation

        /**
         * Verifies the complete verbatim `pg_get_triggerdef(oid, false)` output (never existence-only
         * or substring fragments) under [deparseScope], pinning the full PG17 deparsed `WHEN (...)`
         * condition together with the trigger header, `OF` column order, target relation, and bound
         * trigger function.
         */
        data class ExactTriggerDef(
            /** Exact PG17 deparsed inner `WHEN` predicate rendered inside `WHEN (<expr>)`. */
            val deparsedWhenExpression: String,
            /** Exact `OF <cols>` column list in `pg_trigger.tgattr` declaration order. */
            val definitionColumnsInOrder: List<String>,
            val deparseScope: DeparseSearchPathScope = DeparseSearchPathScope.PG_CATALOG_THEN_TEMP,
            val note: String? = null,
        ) : TriggerWhenClauseExpectation {
            init {
                require(deparsedWhenExpression.isNotBlank()) {
                    "deparsedWhenExpression must not be blank."
                }
                require(definitionColumnsInOrder.none(String::isBlank)) {
                    "definitionColumnsInOrder must not contain blank column names."
                }
            }

            /**
             * Renders the complete expected `pg_get_triggerdef(oid, false)` text for [contract]
             * using PostgreSQL `quote_ident`-formatted [sqlSchema] and [sqlTable].
             */
            fun renderExpectedTriggerDef(
                contract: TriggerContract,
                sqlSchema: String,
                sqlTable: String,
            ): String {
                val timingSql = when (contract.timing) {
                    TriggerTiming.BEFORE -> "BEFORE"
                    TriggerTiming.AFTER -> "AFTER"
                }
                val orderedEvents = listOf(
                    TriggerEvent.INSERT,
                    TriggerEvent.DELETE,
                    TriggerEvent.UPDATE,
                    TriggerEvent.TRUNCATE,
                ).filter { it in contract.events }
                val eventsSql = orderedEvents.joinToString(" OR ") { event ->
                    if (event == TriggerEvent.UPDATE && definitionColumnsInOrder.isNotEmpty()) {
                        "UPDATE OF ${definitionColumnsInOrder.joinToString(", ")}"
                    } else {
                        event.name
                    }
                }
                val levelSql = when (contract.level) {
                    TriggerLevel.ROW -> "FOR EACH ROW"
                    TriggerLevel.STATEMENT -> "FOR EACH STATEMENT"
                }
                val functionTarget = when (deparseScope) {
                    DeparseSearchPathScope.PG_CATALOG_THEN_TEMP -> "$sqlSchema.${contract.functionName}()"
                    DeparseSearchPathScope.TARGET_SCHEMA_THEN_PG_CATALOG_THEN_TEMP -> "${contract.functionName}()"
                }
                return "CREATE TRIGGER ${contract.name} $timingSql $eventsSql ON $sqlSchema.$sqlTable " +
                    "$levelSql WHEN ($deparsedWhenExpression) EXECUTE FUNCTION $functionTarget"
            }
        }

        /** Existing check asserts `tgqual IS NOT NULL`; exact PG17 deparser text still pending observation. */
        data class RequiredPendingExactDeparse(val note: String) : TriggerWhenClauseExpectation
    }

    /**
     * Expected `pg_trigger` metadata (excluding internal FK triggers, handled by
     * [FOREIGN_KEY_INTERNAL_TRIGGER_ENABLED_MODES]).
     *
     * Note on PostgreSQL `tgtype` bitmask:
     * - `ROW = 1`, `BEFORE = 2`, `INSERT = 4`, `DELETE = 8`, `UPDATE = 16`, `TRUNCATE = 32`
     * - `AFTER = 0`, `STATEMENT = 0`
     */
    internal data class TriggerContract(
        val table: String,
        val name: String,
        val isInternal: Boolean,
        val isConstraintTrigger: Boolean,
        val deferrable: Boolean,
        val initDeferred: Boolean,
        val enabledModes: Set<Char>,
        val timing: TriggerTiming,
        val level: TriggerLevel,
        val events: Set<TriggerEvent>,
        /** `UPDATE OF` column names sorted by `COLLATE "C"` ascending; empty when not column-scoped. */
        val columnsSortedC: List<String>,
        val whenClause: TriggerWhenClauseExpectation,
        val oldTable: String?,
        val newTable: String?,
        val functionName: String,
        val functionIdentityArguments: String,
        val optional: Boolean = false,
        val sourceNote: String,
    ) {
        init {
            if (whenClause is TriggerWhenClauseExpectation.ExactTriggerDef) {
                require(whenClause.definitionColumnsInOrder.sorted() == columnsSortedC) {
                    "Trigger '$table.$name' ExactTriggerDef columns ${whenClause.definitionColumnsInOrder} " +
                        "do not match columnsSortedC $columnsSortedC."
                }
            }
        }

        internal val expectedTgtype: Int
            get() {
                var mask = 0
                if (level == TriggerLevel.ROW) mask = mask or TRIGGER_TYPE_ROW
                if (timing == TriggerTiming.BEFORE) mask = mask or TRIGGER_TYPE_BEFORE
                for (event in events) {
                    mask = mask or when (event) {
                        TriggerEvent.INSERT -> TRIGGER_TYPE_INSERT
                        TriggerEvent.DELETE -> TRIGGER_TYPE_DELETE
                        TriggerEvent.UPDATE -> TRIGGER_TYPE_UPDATE
                        TriggerEvent.TRUNCATE -> TRIGGER_TYPE_TRUNCATE
                    }
                }
                return mask
            }
    }

    internal data class ViewColumn(
        val name: String,
        val typeName: String,
    )

    /** How `pg_get_viewdef(oid)` is validated under [DeparseSearchPathScope.TARGET_SCHEMA_THEN_PG_CATALOG_THEN_TEMP]. */
    internal sealed interface ViewDefinitionExpectation {
        /**
         * Requires a non-empty `pg_get_viewdef(oid, false)` projection under the controlled target
         * `search_path` and checks PostgreSQL `LIKE` / `NOT LIKE` patterns with exact SQL `LIKE`
         * semantics (`%` = zero or more code points, `_` = any single code point including newlines,
         * `\` = escape), never downgrading `NOT LIKE` to literal substring containment
         * (`PG54-SIX-27`, `#3788:37014:1`).
         */
        data class PostgresLikePredicates(
            val requiredLikePatterns: List<String>,
            val forbiddenLikePatterns: List<String>,
            val note: String,
        ) : ViewDefinitionExpectation {
            init {
                require(requiredLikePatterns.isNotEmpty() || forbiddenLikePatterns.isNotEmpty()) {
                    "PostgresLikePredicates must declare at least one LIKE or NOT LIKE pattern."
                }
                require(requiredLikePatterns.none(String::isBlank) && forbiddenLikePatterns.none(String::isBlank)) {
                    "LIKE patterns must not be blank."
                }
                require(note.isNotBlank()) { "note must not be blank." }
            }
        }

        /**
         * Requires a non-empty `pg_get_viewdef(oid, false)` projection under the controlled target
         * `search_path` without locking full deparsed view text (`PG54-SIX-27`, `#3788:37014:1`).
         */
        data class NonNullProjectionUnpinnedText(val note: String) : ViewDefinitionExpectation {
            init {
                require(note.isNotBlank()) { "note must not be blank." }
            }
        }

        /**
         * Preserves existing fragment assertions (`LIKE`/`NOT LIKE`) while marking the full exact
         * canonical `pg_get_viewdef` text pending isolated PG17 observation.
         */
        data class ExistingFragmentsPendingExactObservation(
            val requiredFragments: List<String>,
            val forbiddenFragments: List<String>,
            val note: String,
        ) : ViewDefinitionExpectation

        /** Exact `pg_get_viewdef` has not yet been observed on PG17; never derived from SQL/DDL text. */
        data class PendingPg17Observation(val note: String) : ViewDefinitionExpectation
    }

    /** Expected metadata for a read-only security-invoker/barrier view (excluding ACL). */
    internal data class ViewContract(
        val name: String,
        val relKind: Char,
        val relPersistence: Char,
        val updatable: Boolean,
        val forbidInheritance: Boolean,
        /** Ordered column list (`attnum` order) — views compare columns by order, not as a set. */
        val columns: List<ViewColumn>,
        /** Required options in `pg_class.reloptions` (baseline checks `@>` containment; comparator may tighten to exact set if desired). */
        val requiredReloptions: Set<String>,
        val definitionExpectation: ViewDefinitionExpectation,
        val deparseScope: DeparseSearchPathScope,
        val sourceNote: String,
    )

    /** Identifies a retired user trigger that must be absent from the managed schema. */
    internal data class RetiredTriggerRef(
        val table: String,
        val name: String,
    )

    /** Table-level RLS, persistence, and inheritance expectations (excluding ACL). */
    internal data class TableSecurityContract(
        val table: String,
        val relKind: Char,
        val relPersistence: Char,
        val rowSecurityEnabled: Boolean,
        val forceRowSecurity: Boolean,
        val forbidInheritance: Boolean,
        val allowPolicies: Boolean,
        val optional: Boolean = false,
        /** True when already asserted by `cloud-v29-isolation.sql`, `cloud-v29-verify.sql`, or v32 checks. */
        val enforcedByLegacyBaseline: Boolean,
        val sourceNote: String,
    )

    /**
     * Expected `pg_policy` metadata.
     *
     * Note: `polroles = [0]` denotes `PUBLIC` in PostgreSQL `pg_policy` (policy applies to all roles
     * unless narrowed; access control itself is enforced by table ACL + `has_table_privilege` inside
     * the policy predicate).
     */
    internal data class RlsPolicyContract(
        val table: String,
        val name: String,
        /** `pg_policy.polcmd`: `'*'` (ALL), `'r'` (SELECT), `'a'` (INSERT), `'w'` (UPDATE), `'d'` (DELETE). */
        val command: Char,
        val permissive: Boolean,
        /** Expected `pg_policy.polroles` OID list (`0L` = PUBLIC). */
        val roleOids: List<Long>,
        /** Normalized `pg_get_expr(polqual, polrelid)` using [normalizePolicyPredicate]. */
        val normalizedUsingPredicate: String,
        /** `pg_policy.polwithcheck` must be null when this field is null. */
        val normalizedWithCheckPredicate: String?,
        val sourceNote: String,
    )

    private const val TRIGGER_TYPE_ROW: Int = 1
    private const val TRIGGER_TYPE_BEFORE: Int = 2
    private const val TRIGGER_TYPE_INSERT: Int = 4
    private const val TRIGGER_TYPE_DELETE: Int = 8
    private const val TRIGGER_TYPE_UPDATE: Int = 16
    private const val TRIGGER_TYPE_TRUNCATE: Int = 32

    private val POLICY_WHITESPACE_REGEX = Regex("\\s+")
    private val STANDARD_ENABLED_MODES: Set<Char> = setOf('O', 'A')
    private val PUBLIC_ROLE_OIDS: List<Long> = listOf(0L)

    /**
     * Exact deparser-layout normalization matching `cloud-v29-isolation.sql:42`:
     * `replace(regexp_replace(predicate, '[[:space:]]+', ' ', 'g'), '( ', '(')`.
     * Preserves literals, signs, casts, and grouping.
     */
    internal fun normalizePolicyPredicate(rawPredicate: String): String =
        rawPredicate.replace(POLICY_WHITESPACE_REGEX, " ").replace("( ", "(")

    /**
     * Case-sensitive PostgreSQL `LIKE` matcher on Unicode code points (`standard_conforming_strings = on`,
     * default escape `\`). Matches `%` against zero or more code points (including newlines) and `_`
     * against any single code point (including newlines), preserving exact SQL `LIKE` / `NOT LIKE`
     * behavior so `NOT LIKE` is never weakened to literal substring containment (`PG54-SIX-27`).
     */
    internal fun matchesPostgresLike(
        text: String,
        pattern: String,
        escape: Char = '\\',
    ): Boolean {
        val textCps = text.codePoints().toArray()
        val patCps = pattern.codePoints().toArray()
        val escCp = escape.code
        // Token encoding: -1 = '%', -2 = '_', >= 0 = literal Unicode code point.
        val tokens = IntArray(patCps.size)
        var tokenCount = 0
        var i = 0
        while (i < patCps.size) {
            val cp = patCps[i]
            if (cp == escCp) {
                require(i + 1 < patCps.size) {
                    "PostgreSQL LIKE pattern must not end with escape character '$escape'."
                }
                tokens[tokenCount++] = patCps[i + 1]
                i += 2
            } else if (cp == '%'.code) {
                if (tokenCount == 0 || tokens[tokenCount - 1] != -1) {
                    tokens[tokenCount++] = -1
                }
                i += 1
            } else if (cp == '_'.code) {
                tokens[tokenCount++] = -2
                i += 1
            } else {
                tokens[tokenCount++] = cp
                i += 1
            }
        }

        var ti = 0
        var pi = 0
        var starPi = -1
        var starTi = 0
        while (ti < textCps.size) {
            if (pi < tokenCount && (tokens[pi] == -2 || tokens[pi] == textCps[ti])) {
                ti++
                pi++
            } else if (pi < tokenCount && tokens[pi] == -1) {
                starPi = pi
                starTi = ti
                pi++
            } else if (starPi != -1) {
                pi = starPi + 1
                starTi++
                ti = starTi
            } else {
                return false
            }
        }
        while (pi < tokenCount && tokens[pi] == -1) {
            pi++
        }
        return pi == tokenCount
    }

    /**
     * Enabled states required for ALL managed tables' internal FK constraint triggers
     * (generalizing `cloud-v29-verify.sql:40-43` from `agent_frozen_outcomes` to all managed tables;
     * kanban L25-L26).
     */
    internal val FOREIGN_KEY_INTERNAL_TRIGGER_ENABLED_MODES: Set<Char> = STANDARD_ENABLED_MODES

    /** Exact count required across the 4 RLS-enabled tables (`cloud-v29-isolation.sql:68`). */
    internal const val EXPECTED_RLS_POLICY_COUNT: Int = 9

    /**
     * Tables required to have `ENABLE + FORCE ROW LEVEL SECURITY` (`cloud-v29-isolation.sql:22-28`).
     */
    internal val RLS_ENABLED_TABLES: Set<String> = setOf(
        "agents",
        "agent_commits",
        "schedules",
        "acp_client_configs",
    )

    /**
     * Retired legacy projection relations hard-cut under R5 M4 (must be absent from the schema).
     */
    internal val RETIRED_PROJECTION_RELATIONS: Set<String> = setOf(
        "catalog_owner_revision",
        "subagent_directory",
    )

    /**
     * Retired legacy projection function names hard-cut under R5 M4 (all overloads must be absent).
     */
    internal val RETIRED_FUNCTION_NAMES: Set<String> = setOf(
        "bump_catalog_owner_revision",
        "init_catalog_owner_revision",
        "record_agent_catalog_change",
        "record_agent_catalog_delete",
        "subagent_head",
        "subagent_membership_changed",
        "subagent_history_changed",
    )

    /**
     * Retired legacy projection triggers hard-cut under R5 M4 (3 catalog revision + 8 subagent_directory).
     */
    internal val RETIRED_TRIGGERS: List<RetiredTriggerRef> = listOf(
        RetiredTriggerRef("users", "users_init_catalog_owner_revision"),
        RetiredTriggerRef("agents", "agents_catalog_revision_changed"),
        RetiredTriggerRef("agents", "agents_catalog_revision_deleted"),
        RetiredTriggerRef("agents", "subagent_added"),
        RetiredTriggerRef("agents", "subagent_removed"),
        RetiredTriggerRef("agents", "subagent_moved"),
        RetiredTriggerRef("agent_commits", "subagent_appended"),
        RetiredTriggerRef("agent_commits", "subagent_reverted"),
        RetiredTriggerRef("agent_commits", "subagent_rewritten"),
        RetiredTriggerRef("agent_commits", "subagent_reassigned"),
        RetiredTriggerRef("agent_commits", "subagent_history_cleared"),
    )

    /**
     * Required managed functions (13):
     * - 3 v18 historical read-only functions (from `cloud-v29-isolation.sql:74-99`)
     * - 4 v29 Agent SQL / validation functions (absorbed from `cloud-v29-verify.sql:58-82`)
     * - 2 R5 §2.1 `SECURITY DEFINER` projection lane initialization trigger functions (`#11591:2887`)
     * - 1 RS16 provider label trigger function (unpinned body hash per RS16)
     * - 1 fixed-identity trigger function (`reject_identity_change`)
     * - 1 extended agent ownership/identity trigger function (`require_agent_owner`, `#11669:490`)
     * - 1 schedule root trigger function (`require_schedule_root_agent`, dual `proconfig`, unpinned body hash)
     *
     * Total required functions: 3 + 4 + 2 + 1 + 1 + 1 + 1 = 13.
     */
    internal val REQUIRED_FUNCTIONS: List<FunctionContract> = listOf(
        // --- v18 historical functions (cloud-v29-isolation.sql:74-99) ---
        FunctionContract(
            name = "agent_history_position",
            identityArguments = "target integer, through_index bigint",
            fullArguments = "target integer, through_index bigint",
            resultSignature =
                "TABLE(state_id bigint, state_index bigint, state_at timestamp with time zone, " +
                    "state_type text, state_payload jsonb, pending_index bigint, pending_payload jsonb)",
            returnType = "record",
            returnsSet = true,
            language = "sql",
            kind = 'f',
            volatility = 's',
            parallel = 's',
            securityDefiner = false,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.PerObjectAclOwner(
                coCreatedReferenceRelation = "pending_events",
                provenanceNote =
                    "#3788:37013: invoker v18 history function; co-created pending_events is provenance " +
                        "diagnostic only (not a startup equality or privilege substitute; CREATE OR REPLACE " +
                        "preserves existing owner); per-object ownership checked via pg_has_role(roleOid, proowner, 'USAGE').",
            ),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.TargetSchemaThenPgCatalogThenTemp),
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.ExactOneOf(
                allowedHexDigests = setOf("ceb0a66b3930f34e714f4823b283502e743c158c09c74f2d8cf3e86f8af28bd4"),
            ),
            sourceNote = "RL33 §8/§9 kodex-fresh-core-code.sql & switch.sql (PG17 pinned SHA-256); replaces pre-RL33 cloud-v29-isolation.sql:74-99",
        ),
        FunctionContract(
            name = "agent_history_frontier",
            identityArguments = "target integer, through_index bigint",
            fullArguments = "target integer, through_index bigint DEFAULT '9223372036854775807'::bigint",
            resultSignature = "text",
            returnType = "text",
            returnsSet = false,
            language = "sql",
            kind = 'f',
            volatility = 's',
            parallel = 's',
            securityDefiner = false,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.PerObjectAclOwner(
                coCreatedReferenceRelation = "pending_events",
                provenanceNote =
                    "#3788:37013: invoker v18 history function; co-created pending_events is provenance " +
                        "diagnostic only (not a startup equality or privilege substitute; CREATE OR REPLACE " +
                        "preserves existing owner); per-object ownership checked via pg_has_role(roleOid, proowner, 'USAGE').",
            ),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.TargetSchemaThenPgCatalogThenTemp),
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.ExactOneOf(
                allowedHexDigests = setOf("681f51427054900dfb59ae687c01b066608e4cbc04065994d65fdd375c2b593c"),
            ),
            sourceNote = "cloud-v29-isolation.sql:74-99",
        ),
        FunctionContract(
            name = "is_public_agent_commit",
            identityArguments = "k text, j jsonb",
            fullArguments = "k text, j jsonb",
            resultSignature = "boolean",
            returnType = "boolean",
            returnsSet = false,
            language = "sql",
            kind = 'f',
            volatility = 'i',
            parallel = 's',
            securityDefiner = false,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.PerObjectAclOwner(
                coCreatedReferenceRelation = "pending_events",
                provenanceNote =
                    "#3788:37013: invoker v18 history function; co-created pending_events is provenance " +
                        "diagnostic only (not a startup equality or privilege substitute; CREATE OR REPLACE " +
                        "preserves existing owner); per-object ownership checked via pg_has_role(roleOid, proowner, 'USAGE').",
            ),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.PgCatalogOnly),
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.ExactOneOf(
                allowedHexDigests = setOf("1501a866aedcb0471fbcd36a43340b8339f50d52dbe358e118dcb381475540e4"),
            ),
            sourceNote = "cloud-v29-isolation.sql:74-99",
        ),

        // --- v29 policy & validator functions (absorbed from cloud-v29-verify.sql:58-82) ---
        FunctionContract(
            name = "agent_sql_owner_ids",
            identityArguments = "",
            fullArguments = "",
            resultSignature = null,
            returnType = "text",
            returnsSet = true,
            language = "sql",
            kind = 'f',
            volatility = 's',
            parallel = 'u',
            securityDefiner = true,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.MatchesRelationOwner("users"),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.PgCatalogThenTargetSchemaThenTemp),
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.ExactOneOf(
                allowedHexDigests = setOf("2b77d6c40e149fea0cf8b19826fdbb44db7195978489cf47612f04121ddcf12d"),
            ),
            sourceNote = "cloud-v29-verify.sql:58-82 (retired from startup once absorbed)",
        ),
        FunctionContract(
            name = "agent_sql_owner_token",
            identityArguments = "owner_id text",
            fullArguments = "owner_id text",
            resultSignature = null,
            returnType = "text",
            returnsSet = false,
            language = "sql",
            kind = 'f',
            volatility = 's',
            parallel = 'u',
            securityDefiner = false,
            leakproof = false,
            strict = true,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.MatchesRelationOwner("users"),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.PgCatalogOnly),
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.ExactOneOf(
                allowedHexDigests = setOf("2d690ef804767fb3d6f6aa40fb15b840354ea1c5f681e2bd41778a5363a2a7aa"),
            ),
            sourceNote = "cloud-v29-verify.sql:58-82 (retired from startup once absorbed)",
        ),
        FunctionContract(
            name = "agent_frozen_outcome_valid",
            identityArguments = "result jsonb",
            fullArguments = "result jsonb",
            resultSignature = null,
            returnType = "boolean",
            returnsSet = false,
            language = "sql",
            kind = 'f',
            volatility = 'i',
            parallel = 'u',
            securityDefiner = false,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.MatchesRelationOwner("users"),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.PgCatalogOnly),
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.ExactOneOf(
                allowedHexDigests = setOf("ca0694c81ce0b32881b6dc914ee9bc13daa8af0d78fac4cd1bf8e5ecf3e63251"),
            ),
            sourceNote = "cloud-v29-verify.sql:58-82 (retired from startup once absorbed)",
        ),
        FunctionContract(
            name = "agent_pending_items_valid",
            identityArguments = "doc jsonb, legacy boolean",
            fullArguments = "doc jsonb, legacy boolean",
            resultSignature = null,
            returnType = "boolean",
            returnsSet = false,
            language = "sql",
            kind = 'f',
            volatility = 'i',
            parallel = 'u',
            securityDefiner = false,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.MatchesRelationOwner("users"),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.PgCatalogOnly),
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.ExactOneOf(
                allowedHexDigests = setOf("3d0f24d6df65f60015848fcbf3787f188db3bea443e90c0c444493fc8327f4b4"),
            ),
            sourceNote = "cloud-v29-verify.sql:58-82 (retired from startup once absorbed)",
        ),

        // --- R5 §2.1 private SECURITY DEFINER projection lane initialization trigger functions (#11591:2887) ---
        FunctionContract(
            name = "init_tenant_projection_lane",
            identityArguments = "",
            fullArguments = "",
            resultSignature = "trigger",
            returnType = "trigger",
            returnsSet = false,
            language = "plpgsql",
            kind = 'f',
            volatility = 'v',
            parallel = 'u',
            securityDefiner = true,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.PerObjectAclOwner(
                coCreatedReferenceRelation = "projection_lane",
                provenanceNote =
                    "#3788:37013: R5 SECURITY DEFINER projection lane initializer; co-created projection_lane " +
                        "is provenance diagnostic only (not a startup equality); access, invocation, and grants " +
                        "checked separately via per-object pg_has_role(roleOid, proowner, 'USAGE').",
            ),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.PgCatalogThenTargetSchemaThenTemp),
                note = "kodex-fresh-projection.sql:134 pins SET search_path = pg_catalog, <quoted_schema>, pg_temp.",
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.UnpinnedByContract(
                "PG54-SIX-27 (#3788:37014:1): body interpolates target schema identifier (%1\$I); " +
                    "normalized prosrc SHA projection is retained while hash is unpinned by contract " +
                    "(verified via exact signature uniqueness, language/return/attributes, prosqlbody IS NULL, " +
                    "SECURITY DEFINER, exact target search_path, trigger binding, per-object owner, and ACL).",
            ),
            sourceNote = "R5 §2.1 (#11591:2887 kodex-fresh-projection.sql:131-155)",
        ),
        FunctionContract(
            name = "init_user_projection_lanes",
            identityArguments = "",
            fullArguments = "",
            resultSignature = "trigger",
            returnType = "trigger",
            returnsSet = false,
            language = "plpgsql",
            kind = 'f',
            volatility = 'v',
            parallel = 'u',
            securityDefiner = true,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.PerObjectAclOwner(
                coCreatedReferenceRelation = "projection_lane",
                provenanceNote =
                    "#3788:37013: R5 SECURITY DEFINER projection lane initializer; co-created projection_lane " +
                        "is provenance diagnostic only (not a startup equality); access, invocation, and grants " +
                        "checked separately via per-object pg_has_role(roleOid, proowner, 'USAGE').",
            ),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.PgCatalogThenTargetSchemaThenTemp),
                note = "kodex-fresh-projection.sql:161 pins SET search_path = pg_catalog, <quoted_schema>, pg_temp.",
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.UnpinnedByContract(
                "PG54-SIX-27 (#3788:37014:1): body interpolates target schema identifier (%1\$I); " +
                    "normalized prosrc SHA projection is retained while hash is unpinned by contract " +
                    "(verified via exact signature uniqueness, language/return/attributes, prosqlbody IS NULL, " +
                    "SECURITY DEFINER, exact target search_path, trigger binding, per-object owner, and ACL).",
            ),
            sourceNote = "R5 §2.1 (#11591:2887 kodex-fresh-projection.sql:158-182)",
        ),

        // --- RS16 / identity / ownership / schedule trigger functions ---
        FunctionContract(
            name = "require_provider_label",
            identityArguments = "",
            fullArguments = "",
            resultSignature = "trigger",
            returnType = "trigger",
            returnsSet = false,
            language = "plpgsql",
            kind = 'f',
            volatility = 'v',
            parallel = 'u',
            securityDefiner = false,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.PerObjectAclOwner(
                coCreatedReferenceRelation = "users",
                provenanceNote =
                    "#3788:37013: co-created with users/tenants (users is provenance diagnostic only, not a startup " +
                        "equality; OR REPLACE preserves existing owner); per-object ownership checked via " +
                        "pg_has_role(roleOid, proowner, 'USAGE').",
            ),
            proconfigExpectation = ProconfigExpectation.ContainsSearchPathEntry(
                "RS16 (checklist/storage-evolution.md:5, kanban L32): accept any proconfig containing search_path=.",
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.UnpinnedByContract(
                "RS16 (checklist/storage-evolution.md:5, kanban L32): same-version migrations do not replace require_provider_label() body.",
            ),
            sourceNote = "PostgresSchema.kt:1575-1592 + checklist/storage-evolution.md:5 (RS16)",
        ),
        FunctionContract(
            name = "reject_identity_change",
            identityArguments = "",
            fullArguments = "",
            resultSignature = "trigger",
            returnType = "trigger",
            returnsSet = false,
            language = "plpgsql",
            kind = 'f',
            volatility = 'v',
            parallel = 'u',
            securityDefiner = false,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.PerObjectAclOwner(
                coCreatedReferenceRelation = "users",
                provenanceNote =
                    "#3788:37013: co-created with users/tenants (users is provenance diagnostic only, not a startup " +
                        "equality; OR REPLACE preserves existing owner); per-object ownership checked via " +
                        "pg_has_role(roleOid, proowner, 'USAGE').",
            ),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.PgCatalogOnly),
                pendingPg17Confirmation = false,
                note =
                    "Confirmed identical on PG17 single_public and custom_schema (facts_*.json); " +
                        "cloud-v22.sql:19 hardcodes SET search_path TO pg_catalog (sole commit 99634e1fc).",
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.ExactOneOf(
                allowedHexDigests = setOf("03c4a1e9f61dd7e10f97e887398cfcfeed97d3f47fda11d1ade59d06f3ae9963"),
                note =
                    "Observed identical on PG17 single_public and custom_schema (facts_*.json); " +
                        "schema-independent body in cloud-v22.sql:19-22 (sole commit 99634e1fc, never altered in v22-v32 scripts).",
            ),
            sourceNote = "PostgresSchema.kt:1110-1125 (tightened)",
        ),
        FunctionContract(
            name = "require_agent_owner",
            identityArguments = "",
            fullArguments = "",
            resultSignature = "trigger",
            returnType = "trigger",
            returnsSet = false,
            language = "plpgsql",
            kind = 'f',
            volatility = 'v',
            parallel = 'u',
            securityDefiner = false,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.PerObjectAclOwner(
                coCreatedReferenceRelation = "users",
                provenanceNote =
                    "#3788:37013: co-created with users/tenants (users is provenance diagnostic only, not a startup " +
                        "equality; OR REPLACE preserves existing owner); per-object ownership checked via " +
                        "pg_has_role(roleOid, proowner, 'USAGE').",
            ),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(SearchPathConfigSpec.TargetSchemaThenPgCatalogThenTemp),
                pendingPg17Confirmation = false,
                note =
                    "SET search_path FROM CURRENT under trusted <quoted_schema>, pg_catalog, pg_temp " +
                        "(kodex-fresh-core-code.sql:134; matches PG17 single_public and custom_schema behavior).",
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.ExactOneOf(
                allowedHexDigests = setOf("26f1077a25d76d8dbe79a9402f253a03fa2facf8193d3a59c43add6fc1c72cf0"),
                note =
                    "R5 §2.1 extended immutable 5-column AgentIdentity body (#11669:490 kodex-fresh-core-code.sql:134-179; " +
                        "schema-independent PL/pgSQL prosrc; retired PG33 hash a2acd400... intentionally excluded; " +
                        "upgrade.sql must install the exact same prosrc body).",
            ),
            sourceNote = "R5 §1.2 / §2.1 (#11669:490 kodex-fresh-core-code.sql:134-179)",
        ),
        FunctionContract(
            name = "require_schedule_root_agent",
            identityArguments = "",
            fullArguments = "",
            resultSignature = "trigger",
            returnType = "trigger",
            returnsSet = false,
            language = "plpgsql",
            kind = 'f',
            volatility = 'v',
            parallel = 'u',
            securityDefiner = false,
            leakproof = false,
            strict = false,
            requireNullSqlBody = true,
            ownerExpectation = FunctionOwnerExpectation.PerObjectAclOwner(
                coCreatedReferenceRelation = null,
                provenanceNote =
                    "#3788:37013: invoker trigger function co-created with schedules on fresh DBs but added after " +
                        "ALTER on legacy DBs; no uniform owner equality, retains invoker and both proconfig paths; " +
                        "per-object ownership checked via pg_has_role(roleOid, proowner, 'USAGE').",
            ),
            proconfigExpectation = ProconfigExpectation.ExactSingleSearchPathOneOf(
                allowed = listOf(
                    SearchPathConfigSpec.PgCatalogThenTemp,
                    SearchPathConfigSpec.TargetSchemaThenTemp,
                ),
                pendingPg17Confirmation = false,
                note =
                    "Confirmed on PG17 (#3477:15151 pg17-observed): historical.json (v12 upgrade FROM CURRENT " +
                        "per v11-to-v12.sql:7) yields search_path=<pgFormattedSchema>, pg_temp; fresh.json and " +
                        "memberddl.json (PostgresSchema.kt:270) yield search_path=pg_catalog, pg_temp (kanban L31).",
            ),
            bodyHashPolicy = FunctionBodyHashPolicy.UnpinnedByContract(
                "Kanban L31: compatible with unqualified 'FROM agents' (v12 upgrade) and qualified '\$s.agents' (fresh).",
            ),
            sourceNote = "Kanban L31; PostgresSchema.kt:270-280 vs v12-session-directory.sql:67-74",
        ),
    )

    /** Required managed user triggers (7). */
    internal val REQUIRED_TRIGGERS: List<TriggerContract> = listOf(
        TriggerContract(
            table = "agents",
            name = "agents_require_owner",
            isInternal = false,
            isConstraintTrigger = false,
            deferrable = false,
            initDeferred = false,
            enabledModes = STANDARD_ENABLED_MODES,
            timing = TriggerTiming.BEFORE,
            level = TriggerLevel.ROW,
            events = setOf(TriggerEvent.INSERT, TriggerEvent.UPDATE),
            columnsSortedC = listOf("agent_id", "owner_user_id", "parent_agent_id", "root_agent_id", "tenant_id"),
            whenClause = TriggerWhenClauseExpectation.None,
            oldTable = null,
            newTable = null,
            functionName = "require_agent_owner",
            functionIdentityArguments = "",
            sourceNote = "R5 §1.2 / §2.1 (#11669:490 kodex-fresh-core-code.sql:181-182; expanded from 3 to 5 identity columns)",
        ),
        TriggerContract(
            table = "cloud_providers",
            name = "cloud_providers_require_label",
            isInternal = false,
            isConstraintTrigger = false,
            deferrable = false,
            initDeferred = false,
            enabledModes = STANDARD_ENABLED_MODES,
            timing = TriggerTiming.BEFORE,
            level = TriggerLevel.ROW,
            events = setOf(TriggerEvent.INSERT, TriggerEvent.UPDATE),
            columnsSortedC = listOf("label", "owner_kind", "tenant_id"),
            whenClause = TriggerWhenClauseExpectation.None,
            oldTable = null,
            newTable = null,
            functionName = "require_provider_label",
            functionIdentityArguments = "",
            sourceNote = "PostgresSchema.kt:602-616, 1574-1592",
        ),
        TriggerContract(
            table = "tenants",
            name = "tenants_fixed_identity",
            isInternal = false,
            isConstraintTrigger = false,
            deferrable = false,
            initDeferred = false,
            enabledModes = STANDARD_ENABLED_MODES,
            timing = TriggerTiming.BEFORE,
            level = TriggerLevel.ROW,
            events = setOf(TriggerEvent.UPDATE),
            columnsSortedC = listOf("tenant_id"),
            whenClause = TriggerWhenClauseExpectation.ExactTriggerDef(
                deparsedWhenExpression = "(old.tenant_id IS DISTINCT FROM new.tenant_id)",
                definitionColumnsInOrder = listOf("tenant_id"),
                deparseScope = DeparseSearchPathScope.PG_CATALOG_THEN_TEMP,
                note =
                    "Confirmed verbatim pg_get_triggerdef(oid, false) under pg_catalog, pg_temp on PG17 " +
                        "(#3477:15151 pg17-observed fresh.json & memberddl.json); sole origin cloud-v22.sql:23-24.",
            ),
            oldTable = null,
            newTable = null,
            functionName = "reject_identity_change",
            functionIdentityArguments = "",
            sourceNote = "PostgresSchema.kt:602-616, 1102-1134; pg17-observed (#3477:15151)",
        ),
        TriggerContract(
            table = "users",
            name = "users_fixed_identity",
            isInternal = false,
            isConstraintTrigger = false,
            deferrable = false,
            initDeferred = false,
            enabledModes = STANDARD_ENABLED_MODES,
            timing = TriggerTiming.BEFORE,
            level = TriggerLevel.ROW,
            events = setOf(TriggerEvent.UPDATE),
            columnsSortedC = listOf("tenant_id", "user_id"),
            whenClause = TriggerWhenClauseExpectation.ExactTriggerDef(
                deparsedWhenExpression =
                    "((old.user_id IS DISTINCT FROM new.user_id) OR (old.tenant_id IS DISTINCT FROM new.tenant_id))",
                definitionColumnsInOrder = listOf("user_id", "tenant_id"),
                deparseScope = DeparseSearchPathScope.PG_CATALOG_THEN_TEMP,
                note =
                    "Confirmed verbatim pg_get_triggerdef(oid, false) under pg_catalog, pg_temp on PG17 " +
                        "(#3477:15151 pg17-observed fresh.json & memberddl.json); sole origin cloud-v22.sql:25-27 " +
                        "(PG17 expands row-constructor IS DISTINCT FROM into OR of per-column IS DISTINCT FROM).",
            ),
            oldTable = null,
            newTable = null,
            functionName = "reject_identity_change",
            functionIdentityArguments = "",
            sourceNote = "PostgresSchema.kt:602-616, 1102-1134; pg17-observed (#3477:15151)",
        ),
        TriggerContract(
            table = "tenants",
            name = "tenants_init_projection_lane",
            isInternal = false,
            isConstraintTrigger = false,
            deferrable = false,
            initDeferred = false,
            enabledModes = STANDARD_ENABLED_MODES,
            timing = TriggerTiming.AFTER,
            level = TriggerLevel.ROW,
            events = setOf(TriggerEvent.INSERT),
            columnsSortedC = emptyList(),
            whenClause = TriggerWhenClauseExpectation.None,
            oldTable = null,
            newTable = null,
            functionName = "init_tenant_projection_lane",
            functionIdentityArguments = "",
            sourceNote = "R5 §2.1 (#11591:2887 kodex-fresh-projection.sql:190-193)",
        ),
        TriggerContract(
            table = "users",
            name = "users_init_projection_lanes",
            isInternal = false,
            isConstraintTrigger = false,
            deferrable = false,
            initDeferred = false,
            enabledModes = STANDARD_ENABLED_MODES,
            timing = TriggerTiming.AFTER,
            level = TriggerLevel.ROW,
            events = setOf(TriggerEvent.INSERT),
            columnsSortedC = emptyList(),
            whenClause = TriggerWhenClauseExpectation.None,
            oldTable = null,
            newTable = null,
            functionName = "init_user_projection_lanes",
            functionIdentityArguments = "",
            sourceNote = "R5 §2.1 (#11591:2887 kodex-fresh-projection.sql:195-198)",
        ),
        TriggerContract(
            table = "schedules",
            name = "schedules_require_root_agent",
            isInternal = false,
            isConstraintTrigger = false,
            deferrable = false,
            initDeferred = false,
            enabledModes = STANDARD_ENABLED_MODES,
            timing = TriggerTiming.BEFORE,
            level = TriggerLevel.ROW,
            events = setOf(TriggerEvent.INSERT, TriggerEvent.UPDATE),
            columnsSortedC = listOf("root_agent_id"),
            whenClause = TriggerWhenClauseExpectation.None,
            oldTable = null,
            newTable = null,
            functionName = "require_schedule_root_agent",
            functionIdentityArguments = "",
            sourceNote = "Previously unchecked at runtime; checked by v29-to-v30.sql:676, 2112",
        ),
    )

    /** Read-only security-invoker/barrier views (2). */
    internal val REQUIRED_VIEWS: List<ViewContract> = listOf(
        ViewContract(
            name = "session_catalog_view",
            relKind = 'v',
            relPersistence = 'p',
            updatable = false,
            forbidInheritance = true,
            columns = listOf(
                ViewColumn("root_agent_id", "int4"),
                ViewColumn("cwd_environment", "text"),
                ViewColumn("cwd_path", "text"),
                ViewColumn("provider_config", "jsonb"),
                ViewColumn("name", "text"),
                ViewColumn("archived_at", "timestamptz"),
                ViewColumn("session_lifecycle", "text"),
                ViewColumn("frontier_is_error", "bool"),
                ViewColumn("created_at", "timestamptz"),
                ViewColumn("updated_at", "timestamptz"),
                ViewColumn("session_type", "text"),
                ViewColumn("owner_user_id", "text"),
                ViewColumn("tenant_id", "text"),
            ),
            requiredReloptions = setOf("security_invoker=true", "security_barrier=true"),
            definitionExpectation = ViewDefinitionExpectation.PostgresLikePredicates(
                requiredLikePatterns = listOf(
                    "%durable\\_phase%",
                    "%completed\\_failure%",
                    "%completed\\_cancelled%",
                ),
                forbiddenLikePatterns = listOf(
                    "%catalog\\_frontier%",
                    "%agent\\_history\\_frontier%",
                ),
                note =
                    "R5 M4 (#11669:490 kodex-fresh-core-code.sql:184-190): requires durable_phase folding both " +
                        "completed_failure and completed_cancelled into frontier_is_error, and forbids retired " +
                        "catalog_frontier and agent_history_frontier (using escaped '\\_' for literal underscores " +
                        "under exact SQL LIKE semantics), alongside controlled target search_path non-empty " +
                        "viewdef projection, ordered 13 columns/types, v/p, no inheritance, non-updatability, " +
                        "security_invoker/barrier, and ACL.",
            ),
            deparseScope = DeparseSearchPathScope.TARGET_SCHEMA_THEN_PG_CATALOG_THEN_TEMP,
            sourceNote = "R5 M4 (#11669:490 kodex-fresh-core-code.sql:184-190); cloud-v29-isolation.sql:29-33",
        ),
        ViewContract(
            name = "agent_timeline_preview_view",
            relKind = 'v',
            relPersistence = 'p',
            updatable = false,
            forbidInheritance = true,
            columns = listOf(
                ViewColumn("agent_id", "int4"),
                ViewColumn("commit_index", "int8"),
                ViewColumn("part_index", "int4"),
                ViewColumn("commit_type", "text"),
                ViewColumn("created_at", "timestamptz"),
                ViewColumn("payload_bytes", "int4"),
                ViewColumn("preview", "text"),
            ),
            requiredReloptions = setOf("security_invoker=true", "security_barrier=true"),
            definitionExpectation = ViewDefinitionExpectation.NonNullProjectionUnpinnedText(
                "PG54-SIX-27 (#3788:37014:1): requires non-empty trusted-path pg_get_viewdef projection " +
                    "without adding full-text constraints (preserving ordered 7 columns/types, v/p, no " +
                    "inheritance, non-updatability, security_invoker/barrier, and ACL).",
            ),
            deparseScope = DeparseSearchPathScope.TARGET_SCHEMA_THEN_PG_CATALOG_THEN_TEMP,
            sourceNote = "PostgresSchema.kt:597-601; cloud-v29-isolation.sql:29-33",
        ),
    )

    /**
     * Table-level RLS/FORCE RLS, persistence, and inheritance expectations for all 35 required
     * managed tables (legacy `catalog_owner_revision` and optional `subagent_directory` retired
     * under R5 M4 and replaced by `projection_lane` and `projection_change`; RL33 adds private
     * `agent_acp_session_cursors`). Combined with [REQUIRED_VIEWS] (2), partitions all 37 managed
     * relations.
     */
    internal val TABLE_SECURITY_CONTRACTS: List<TableSecurityContract> = listOf(
        // --- 4 ENABLE + FORCE RLS tables (cloud-v29-isolation.sql:22-28) ---
        rlsTable("agents", "cloud-v29-isolation.sql:22-28"),
        rlsTable("agent_commits", "cloud-v29-isolation.sql:22-28"),
        rlsTable("schedules", "cloud-v29-isolation.sql:22-28"),
        rlsTable("acp_client_configs", "cloud-v29-isolation.sql:22-28"),

        // --- 5 baseline non-RLS tables (cloud-v29-isolation.sql:22-28) ---
        nonRlsTable("schema_version", enforcedByLegacyBaseline = true, sourceNote = "cloud-v29-isolation.sql:22-28"),
        nonRlsTable(
            "tenants",
            enforcedByLegacyBaseline = true,
            sourceNote = "cloud-v29-isolation.sql:22-28; PostgresSchema.kt:789",
        ),
        nonRlsTable("users", enforcedByLegacyBaseline = true, sourceNote = "cloud-v29-isolation.sql:22-28"),
        nonRlsTable(
            "cloud_system_policy",
            enforcedByLegacyBaseline = true,
            sourceNote = "cloud-v29-isolation.sql:22-28",
        ),
        nonRlsTable(
            "cloud_admin_audit_logs",
            enforcedByLegacyBaseline = true,
            sourceNote = "cloud-v29-isolation.sql:22-28",
        ),

        // --- 4 individually checked non-RLS private tables ---
        nonRlsTable(
            "agent_frozen_outcomes",
            enforcedByLegacyBaseline = true,
            sourceNote = "cloud-v29-verify.sql:19-22 (retired from startup once absorbed)",
        ),
        nonRlsTable(
            "agent_compact_receipts",
            enforcedByLegacyBaseline = true,
            sourceNote = "PostgresSchema.kt (manual compact receipts)",
        ),
        nonRlsTable(
            "agent_acp_session_cursors",
            enforcedByLegacyBaseline = false,
            sourceNote = "RL33 §7/§8 private per-agent ACP session cursor table (K)",
        ),
        nonRlsTable(
            "email_challenges",
            enforcedByLegacyBaseline = true,
            sourceNote = "PostgresSchema.kt:1170-1186",
        ),
        nonRlsTable(
            "email_send_limits",
            enforcedByLegacyBaseline = true,
            sourceNote = "PostgresSchema.kt:1170-1186",
        ),

        // --- 2 R5 §2.1 bounded projection journal private ordinary tables (#11591:2887) ---
        nonRlsTable(
            "projection_lane",
            enforcedByLegacyBaseline = false,
            sourceNote = "R5 §2.1 / M4 (#11591:2887 kodex-fresh-projection.sql:70-104)",
        ),
        nonRlsTable(
            "projection_change",
            enforcedByLegacyBaseline = false,
            sourceNote = "R5 §2.1 / M4 (#11591:2887 kodex-fresh-projection.sql:109-122)",
        ),

        // --- 19 remaining managed private ordinary tables (extended uniformly under Stage 1) ---
        nonRlsTable("scheduled_jobs", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("pending_events", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("pg_wakeup_outbox", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("tenant_invitations", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("tenant_shared_settings", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("user_shared_settings", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("user_notification_hooks", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("cloud_mcp_servers", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("cloud_backend_metadata", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("cloud_environments", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("cloud_environment_shells", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("cloud_device_tokens", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("cloud_browser_sessions", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable(
            "user_web_push_subscriptions",
            enforcedByLegacyBaseline = false,
            sourceNote = "Stage 1 unified projection",
        ),
        nonRlsTable(
            "cloud_webauthn_credentials",
            enforcedByLegacyBaseline = false,
            sourceNote = "Stage 1 unified projection",
        ),
        nonRlsTable("cloud_providers", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("cloud_oauth_attempts", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("cloud_device_auth", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
        nonRlsTable("cloud_passkey_challenges", enforcedByLegacyBaseline = false, sourceNote = "Stage 1 unified projection"),
    )

    private const val TENANT_FILTER_EXPR: String =
        "(tenant_id = NULLIF(current_setting('kodex.current_tenant_id'::text, true), ''::text))"

    /**
     * Exact closed set of 9 RLS policies for v29+ runtime validation (`cloud-v29-isolation.sql:35-68`
     * with `scoped = true`, enforced by `PostgresSchema.kt:533` requiring `agent_frozen_outcomes`).
     *
     * Note: `cloud-v29-isolation.sql` remains frozen and reusable; this contract mirrors the exact
     * v32 post-v29 expected policy set for declarative comparison and diagnostics.
     */
    internal val REQUIRED_RLS_POLICIES: List<RlsPolicyContract> = listOf(
        RlsPolicyContract(
            table = "agents",
            name = "agents_access",
            command = '*',
            permissive = true,
            roleOids = PUBLIC_ROLE_OIDS,
            normalizedUsingPredicate = "has_table_privilege(('agents'::regclass)::oid, 'INSERT'::text)",
            normalizedWithCheckPredicate = null,
            sourceNote = "cloud-v29-isolation.sql:44-45, 63-64",
        ),
        RlsPolicyContract(
            table = "agents",
            name = "agents_tenant_read",
            command = 'r',
            permissive = true,
            roleOids = PUBLIC_ROLE_OIDS,
            normalizedUsingPredicate =
                "(" + TENANT_FILTER_EXPR +
                    " AND (strpos(current_setting(('kodex.agent_owners_'::text || " +
                    "\"left\"(agent_sql_owner_token(owner_user_id), 2)), true), " +
                    "((':'::text || agent_sql_owner_token(owner_user_id)) || ':'::text)) > 0))",
            normalizedWithCheckPredicate = null,
            sourceNote = "cloud-v29-isolation.sql:49-54, 63-64 (scoped = true; v29+)",
        ),
        RlsPolicyContract(
            table = "agent_commits",
            name = "agent_commits_access",
            command = '*',
            permissive = true,
            roleOids = PUBLIC_ROLE_OIDS,
            normalizedUsingPredicate = "has_table_privilege(('agent_commits'::regclass)::oid, 'INSERT'::text)",
            normalizedWithCheckPredicate = null,
            sourceNote = "cloud-v29-isolation.sql:44-45, 63-64",
        ),
        RlsPolicyContract(
            table = "agent_commits",
            name = "agent_commits_private_payload",
            command = 'r',
            permissive = false,
            roleOids = PUBLIC_ROLE_OIDS,
            normalizedUsingPredicate =
                "(has_table_privilege(('agent_commits'::regclass)::oid, 'INSERT'::text) " +
                    "OR is_public_agent_commit(commit_type, payload))",
            normalizedWithCheckPredicate = null,
            sourceNote = "cloud-v29-isolation.sql:46-48, 63-64 (RESTRICTIVE)",
        ),
        RlsPolicyContract(
            table = "agent_commits",
            name = "agent_commits_tenant_read",
            command = 'r',
            permissive = true,
            roleOids = PUBLIC_ROLE_OIDS,
            normalizedUsingPredicate =
                "(EXISTS (SELECT FROM agents a WHERE ((a.agent_id = agent_commits.agent_id) " +
                    "AND (a.tenant_id = NULLIF(current_setting('kodex.current_tenant_id'::text, true), ''::text)))))",
            normalizedWithCheckPredicate = null,
            sourceNote = "cloud-v29-isolation.sql:55-56, 63-64",
        ),
        RlsPolicyContract(
            table = "schedules",
            name = "schedules_access",
            command = '*',
            permissive = true,
            roleOids = PUBLIC_ROLE_OIDS,
            normalizedUsingPredicate = "has_table_privilege(('schedules'::regclass)::oid, 'INSERT'::text)",
            normalizedWithCheckPredicate = null,
            sourceNote = "cloud-v29-isolation.sql:44-45, 63-64",
        ),
        RlsPolicyContract(
            table = "schedules",
            name = "schedules_tenant_read",
            command = 'r',
            permissive = true,
            roleOids = PUBLIC_ROLE_OIDS,
            normalizedUsingPredicate =
                "(EXISTS (SELECT FROM agents a WHERE ((a.agent_id = schedules.root_agent_id) " +
                    "AND (a.tenant_id = NULLIF(current_setting('kodex.current_tenant_id'::text, true), ''::text)))))",
            normalizedWithCheckPredicate = null,
            sourceNote = "cloud-v29-isolation.sql:57-58, 63-64",
        ),
        RlsPolicyContract(
            table = "acp_client_configs",
            name = "acp_client_configs_access",
            command = '*',
            permissive = true,
            roleOids = PUBLIC_ROLE_OIDS,
            normalizedUsingPredicate = "has_table_privilege(('acp_client_configs'::regclass)::oid, 'INSERT'::text)",
            normalizedWithCheckPredicate = null,
            sourceNote = "cloud-v29-isolation.sql:44-45, 63-64",
        ),
        RlsPolicyContract(
            table = "acp_client_configs",
            name = "acp_client_configs_tenant_read",
            command = 'r',
            permissive = true,
            roleOids = PUBLIC_ROLE_OIDS,
            normalizedUsingPredicate =
                "(" + TENANT_FILTER_EXPR +
                    " AND ((owner_kind = 'tenant'::text) OR " +
                    "(user_id = NULLIF(current_setting('kodex.current_user_id'::text, true), ''::text))))",
            normalizedWithCheckPredicate = null,
            sourceNote = "cloud-v29-isolation.sql:59-60, 63-64",
        ),
    )

    private fun rlsTable(table: String, sourceNote: String): TableSecurityContract =
        TableSecurityContract(
            table = table,
            relKind = 'r',
            relPersistence = 'p',
            rowSecurityEnabled = true,
            forceRowSecurity = true,
            forbidInheritance = true,
            allowPolicies = true,
            optional = false,
            enforcedByLegacyBaseline = true,
            sourceNote = sourceNote,
        )

    private fun nonRlsTable(
        table: String,
        optional: Boolean = false,
        enforcedByLegacyBaseline: Boolean,
        sourceNote: String,
    ): TableSecurityContract =
        TableSecurityContract(
            table = table,
            relKind = 'r',
            relPersistence = 'p',
            rowSecurityEnabled = false,
            forceRowSecurity = false,
            forbidInheritance = true,
            allowPolicies = false,
            optional = optional,
            enforcedByLegacyBaseline = enforcedByLegacyBaseline,
            sourceNote = sourceNote,
        )
}
