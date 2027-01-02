package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.agentstorage.postgres.logicalAppSchemaName
import io.github.stream29.kodex.agentstorage.postgres.logicalReadOnlySchemaName
import io.github.stream29.kodex.auth.FenceFunctionBodyFacts
import io.github.stream29.kodex.auth.TransitionCommitPatchExpectedColumns
import io.github.stream29.kodex.auth.TransitionLBusinessTableSet
import io.github.stream29.kodex.auth.TransitionLBusinessTables
import io.github.stream29.kodex.auth.TransitionLR8ViewKind
import io.github.stream29.kodex.auth.evaluateTransitionLRowShapeCheckDef
import io.github.stream29.kodex.auth.isExpectedTransitionLAclDiffFields
import io.github.stream29.kodex.auth.isExpectedTransitionLDiffFields
import io.github.stream29.kodex.auth.parseAndVerifyFenceFunctionBody
import io.github.stream29.kodex.auth.verifyTransitionLR8ViewDefinition
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import java.sql.Connection

/**
 * Exact post-lock runtime PostgreSQL schema phase recognized by `0.24.0` on the `legacy33 -> 0.24.0`
 * rolling migration edge (§2 L16, §5 L41, HU39 §5 L50).
 *
 * - [L0]: Post-S1 (`switch.sql`) logical transition state (`schema_version = 33`, target 34
 *   business tables + `kodex_v24_commit_patch` + `kodex_v24_progress`, both R8 logical schemas,
 *   34 active `kodex_v24_fence_write` triggers, and `kodex_v24_row_shape_check` `NOT VALID`).
 * - [L1]: Post-O (`clean.sql`) logical transition state (identical to [L0] except
 *   `kodex_v24_row_shape_check` is `VALIDATED` and `kodex_v24_commit_patch` is empty).
 * - [F]: Post-C (`contract.sql`) or fresh-install final state (`schema_version = (0, 24, 0, false)`,
 *   zero R8/staging/fence leftovers, full Exact contract).
 */
public enum class KodexRuntimeSchemaPhase {
    L0,
    L1,
    F,
}

internal enum class SchemaVersionColumnLayout {
    LegacyTwoColumn,
    SemVerFiveColumn,
    Unknown,
}

private val TransitionBusinessTables: List<String> = TransitionLBusinessTables

private val TransitionBusinessTableSet: Set<String> = TransitionLBusinessTableSet

private val TransitionStagingTables: Set<String> = setOf(
    "kodex_v24_commit_patch",
    "kodex_v24_progress",
)

private val TransitionAllowedPhysicalV24Relations: Set<String> = setOf(
    "kodex_v24_commit_patch",
    "kodex_v24_commit_patch_pkey",
    "idx_kodex_v24_commit_patch_agent",
    "kodex_v24_progress",
    "kodex_v24_progress_pkey",
)

private val TransitionAllowedPhysicalV24Constraints: Set<String> = setOf(
    "agent_commits.kodex_v24_row_shape_check",
    "kodex_v24_commit_patch.kodex_v24_commit_patch_pkey",
    "kodex_v24_commit_patch.kodex_v24_commit_patch_nonneg_check",
    "kodex_v24_commit_patch.kodex_v24_commit_patch_public_eq_check",
    "kodex_v24_commit_patch.kodex_v24_commit_patch_commit_id_fkey",
    "kodex_v24_progress.kodex_v24_progress_pkey",
    "kodex_v24_progress.kodex_v24_progress_singleton_check",
    "kodex_v24_progress.kodex_v24_progress_nonneg_check",
)

private val TransitionCommitPatchColumns: List<Pair<String, String>> = TransitionCommitPatchExpectedColumns

private val TransitionProgressColumns: List<Pair<String, String>> = listOf(
    "id" to "smallint",
    "barrier_xid" to "text",
    "base_upper_agent_id" to "integer",
    "base_cursor_agent_id" to "integer",
    "base_scan_done" to "boolean",
    "base_batches" to "bigint",
    "dirty_batches" to "bigint",
    "dirty_rows_consumed" to "bigint",
    "clean_upper_commit_id" to "bigint",
    "clean_cursor_commit_id" to "bigint",
    "clean_batches" to "bigint",
    "clean_rows_applied" to "bigint",
    "clean_rows_disappeared" to "bigint",
    "updated_at" to "timestamp with time zone",
)

private val TransitionR8CommitsViewColumns: List<Pair<String, String>> = listOf(
    "id" to "bigint",
    "agent_id" to "integer",
    "commit_index" to "bigint",
    "part_index" to "integer",
    "commit_type" to "text",
    "created_at" to "timestamp with time zone",
    "payload" to "jsonb",
    "source_event_id" to "text",
)

private val TransitionR8PreviewViewColumns: List<Pair<String, String>> = listOf(
    "agent_id" to "integer",
    "commit_index" to "bigint",
    "part_index" to "integer",
    "commit_type" to "text",
    "created_at" to "timestamp with time zone",
    "payload_bytes" to "integer",
    "preview" to "text",
)

private val TransitionNewAgentIndexes: List<String> = listOf(
    "idx_agents_turn_non_parked",
    "idx_agents_cancelling_handoff",
    "idx_agents_roots_owner_updated",
    "idx_agents_roots_owner_unarchived_updated",
    "idx_agents_roots_owner_env_cwd_updated",
    "idx_agents_roots_owner_env_cwd_unarchived_updated",
    "idx_agents_subagent_await",
    "idx_agents_subagent_history",
)

private val TransitionAgentCheckConstraints: List<String> = listOf(
    "agents_turn_status_check",
    "agents_durable_phase_check",
    "agents_head_commit_index_check",
    "agents_durable_version_check",
    "agents_child_count_check",
    "agents_root_agent_id_check",
)

private val TransitionRetiredRelations: List<String> = listOf(
    "catalog_owner_revision",
    "subagent_directory",
    "kodex_v24_dirty",
    "kodex_v24_blocker",
    "kodex_v24_agent_coverage",
    "idx_agents_turn_open",
    "idx_agents_owner_unarchived_updated",
    "idx_agents_roots_owner_env_cwd",
)

private val TransitionRetiredFunctions: List<String> = listOf(
    "bump_catalog_owner_revision",
    "init_catalog_owner_revision",
    "record_agent_catalog_change",
    "record_agent_catalog_delete",
    "subagent_head",
    "subagent_membership_changed",
    "subagent_history_changed",
)

private const val RequireAgentOwnerSha256: String =
    "26f1077a25d76d8dbe79a9402f253a03fa2facf8193d3a59c43add6fc1c72cf0"

private const val AgentHistoryPositionTargetSha256: String =
    "ceb0a66b3930f34e714f4823b283502e743c158c09c74f2d8cf3e86f8af28bd4"

/** Canonical whitespace-collapsed `prosrc` SHA-256 of `<logical>.kodex_v24_patch_mismatch()`. */
private const val CanonicalPatchMismatchProsrcSha256: String =
    "53829f2617f3812b54e32267f26668984f6c2cd693ae9328e45caef99a305cd8"

/** Canonical whitespace-collapsed `prosrc` SHA-256 of `<logical>.agent_history_position(integer, bigint)`. */
private const val CanonicalHistoryPositionProsrcSha256: String =
    "b66a3b6728575444fe40eff4d6c199ef58383678885bf2a06150d1136fc07a0d"

/** Canonical whitespace-collapsed `prosrc` SHA-256 of `<logical>.agent_history_frontier(integer, bigint)`. */
private const val CanonicalHistoryFrontierProsrcSha256: String =
    "de5b9810d7c3d23e87a074c1da75d9fcff8b39633920389ad0196673c8f344c7"

private data class TransitionLCatalogOutcome(
    val phase: KodexRuntimeSchemaPhase,
    val r8RoOwnerName: String,
)

private val TransitionExpectedReadOnlyPhysicalRelations: Set<String> = setOf(
    "agents",
    "acp_client_configs",
    "session_catalog_view",
)

private val TransitionExpectedReadOnlyLogicalViews: Set<String> = setOf(
    "agent_commits",
    "agent_timeline_preview_view",
)

internal fun observeSchemaVersionColumnLayout(
    connection: Connection,
    namespaceOid: Long,
): SchemaVersionColumnLayout = connection.withBuiltinSearchPath {
    connection.prepareStatement(
        """
        SELECT pg_catalog.string_agg(a.attname::pg_catalog.text, ',' ORDER BY a.attname)
        FROM pg_catalog.pg_attribute a
        JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
        WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
          AND c.relname OPERATOR(pg_catalog.=) 'schema_version'::pg_catalog.name
          AND c.relkind OPERATOR(pg_catalog.=) 'r'::pg_catalog."char"
          AND a.attnum > 0
          AND NOT a.attisdropped
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return@use SchemaVersionColumnLayout.Unknown
            when (rs.getString(1)) {
                "singleton,version" -> SchemaVersionColumnLayout.LegacyTwoColumn
                "maintenance,major,minor,patch,singleton" -> SchemaVersionColumnLayout.SemVerFiveColumn
                else -> SchemaVersionColumnLayout.Unknown
            }
        }
    }
}

/**
 * Verifies that zero `0.24.0` rolling-migration leftovers (`<schema>_v24_app`, `<schema>_v24_ro`,
 * `kodex_v24_*` relations/functions/triggers/constraints, or `kodex_expand_*` objects) remain
 * in final state `F`.
 */
internal fun verifyNoTransitionLeftoversInFinalSchema(
    connection: Connection,
    physicalSchema: String,
    namespaceOid: Long,
) {
    val appSchema = logicalAppSchemaName(physicalSchema)
    val roSchema = logicalReadOnlySchemaName(physicalSchema)
    val leftovers = connection.withBuiltinSearchPath {
        buildList<String> {
            connection.prepareStatement(
                """
                SELECT n.nspname::pg_catalog.text
                FROM pg_catalog.pg_namespace n
                WHERE n.nspname IN (?, ?)
                ORDER BY n.nspname
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, appSchema)
                stmt.setString(2, roSchema)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) add("schema:${rs.getString(1)}")
                }
            }
            connection.prepareStatement(
                """
                SELECT c.relkind::pg_catalog.text, c.relname::pg_catalog.text
                FROM pg_catalog.pg_class c
                WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                  AND (pg_catalog.starts_with(c.relname::pg_catalog.text, 'kodex_v24_')
                       OR pg_catalog.starts_with(c.relname::pg_catalog.text, 'kodex_expand_'))
                ORDER BY c.relname
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, namespaceOid)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) add("relation(${rs.getString(1)}):${rs.getString(2)}")
                }
            }
            connection.prepareStatement(
                """
                SELECT p.proname::pg_catalog.text
                FROM pg_catalog.pg_proc p
                WHERE p.pronamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                  AND (pg_catalog.starts_with(p.proname::pg_catalog.text, 'kodex_v24_')
                       OR pg_catalog.starts_with(p.proname::pg_catalog.text, 'kodex_expand_'))
                ORDER BY p.proname
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, namespaceOid)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) add("function:${rs.getString(1)}")
                }
            }
            connection.prepareStatement(
                """
                SELECT c.relname::pg_catalog.text, t.tgname::pg_catalog.text
                FROM pg_catalog.pg_trigger t
                JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
                WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                  AND NOT t.tgisinternal
                  AND (pg_catalog.starts_with(t.tgname::pg_catalog.text, 'kodex_v24_')
                       OR pg_catalog.starts_with(t.tgname::pg_catalog.text, 'kodex_expand_'))
                ORDER BY c.relname, t.tgname
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, namespaceOid)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) add("trigger:${rs.getString(1)}.${rs.getString(2)}")
                }
            }
            connection.prepareStatement(
                """
                SELECT c.relname::pg_catalog.text, k.conname::pg_catalog.text
                FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
                WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                  AND (pg_catalog.starts_with(k.conname::pg_catalog.text, 'kodex_v24_')
                       OR pg_catalog.starts_with(k.conname::pg_catalog.text, 'kodex_expand_'))
                ORDER BY c.relname, k.conname
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, namespaceOid)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) add("constraint:${rs.getString(1)}.${rs.getString(2)}")
                }
            }
        }
    }
    check(leftovers.isEmpty()) {
        "Final PostgreSQL schema '$physicalSchema' contains leftover rolling-migration objects: $leftovers."
    }
}

/**
 * Verifies exact post-lock `L0` or `L1` transition schema state on the `legacy33 -> 0.24.0` edge
 * matching `scripts/maintenance/to-0-24-0/{switch.sql,clean.sql}` byte-for-byte.
 *
 * Refuses pure `legacy33`, Expand `E`, `S0`, partial/drifted R8, missing fences, retired objects,
 * or corrupt `L1` (validated row-shape check with non-empty patch table). Never degrades or skips
 * `Pending*` expectations.
 */
internal fun verifyTransitionLSchema(
    connection: Connection,
    catalog: PostgresSchemaCatalog,
    acl: SchemaAclProjection,
    expectedDatabase: String,
    spec: KodexPersistenceVersionSpec,
    writerRoleName: String = acl.currentUserName,
    customReadOnlyRole: String? = null,
): KodexRuntimeSchemaPhase {
    check(spec.directPredecessor == KodexSchemaSource.Legacy33) {
        "Transition L0/L1 state is only valid on the legacy33 -> ${spec.schemaVersion.canonical} edge " +
            "(current direct predecessor is ${spec.directPredecessor.token})."
    }
    catalog.rejectLegacySessions()
    check(connection.isTrustedSchemaNamespace(catalog.namespaceOid, catalog.schema)) {
        "PostgreSQL schema '${catalog.schema}' (oid=${catalog.namespaceOid}) is not a trusted namespace."
    }
    val physIdent = quotePostgresIdentifier(catalog.schema)
    val appSchema = logicalAppSchemaName(catalog.schema)
    val roSchema = logicalReadOnlySchemaName(catalog.schema)

    // 1. Verify database identity + exact legacy33 schema_version row (singleton=true, version=33) + ACL.
    when (
        val versionOutcome = verifyOfflineDirectPredecessorSchemaVersion(
            connection = connection,
            targetSchema = catalog.schema,
            expectedDatabase = expectedDatabase,
            spec = spec,
            signedExpectedSource = KodexSchemaSource.Legacy33,
            verifyAcl = true,
            writerRoleName = writerRoleName,
            customReadOnlyRole = customReadOnlyRole,
        )
    ) {
        is SchemaVersionGateResult.Matched -> {
            check(versionOutcome.observed == ObservedSchemaVersion.Legacy33) {
                "Expected legacy33 schema_version row in L0/L1 transition state, observed ${versionOutcome.observed.displayToken}."
            }
        }
        is SchemaVersionGateResult.Rejected -> error(versionOutcome.formatMessage())
    }

    // 2. Declaratively verify all 34 target business tables, 7 sequences, 2 views, 13 functions,
    //    7 normal triggers, and 9 RLS policies via compareManagedSchema, allowing ONLY the exact
    //    signed L0/L1 structural deltas (schema_version legacy33, kodex_v24_row_shape_check on
    //    agent_commits, and kodex_v24_fence_write on the 34 business tables). Every other diff
    //    (including any Pending* or retired object) fails closed immediately.
    val projection = catalog.requireProjection()
    val rawDiffs = compareManagedSchema(projection, AllRetiredRelations)
    val unexpectedDiffs = rawDiffs.filterNot(::isExpectedTransitionLDiff)
    check(unexpectedDiffs.isEmpty()) {
        val preview = unexpectedDiffs.take(20).joinToString("; ") {
            "${it.objectType}[${it.objectName}].${it.field}: expected=${it.expected}, actual=${it.actual}"
        }
        "PostgreSQL transition L0/L1 schema '${catalog.schema}' failed declarative body validation " +
            "(${unexpectedDiffs.size} unexpected differences): $preview"
    }

    // 3. Verify exact L0/L1 post-switch/clean catalog facts, retired object absence, staging tables,
    //    row-shape CHECK (L0 NOT VALID vs L1 VALIDATED + 0 patches), exact patch FK columns,
    //    exact 34 active kodex_v24_fence_write triggers + bodies/owners/ACLs, and R8 schemas/views/
    //    pg_depend/viewdefs/functions/owners/ACLs.
    val catalogOutcome = connection.withBuiltinSearchPath {
        verifyTransitionLCatalogAndR8(
            connection = connection,
            physicalSchema = catalog.schema,
            namespaceOid = catalog.namespaceOid,
            appSchema = appSchema,
            roSchema = roSchema,
            requiredAllowedVersion = spec.applicationVersion.canonical,
            writerRoleName = writerRoleName,
            customReadOnlyRole = customReadOnlyRole,
        )
    }

    // 4. Enforce the full PG54 ACL matrix across all 35 physical relations, 7 sequences, 13 managed
    //    functions, PUBLIC, is_grantable, defaultAcls, and aclexplode grantee closure, allowing ONLY
    //    the exact R2b L0/L1 transition deltas (revoked physical bypass + minimal r8RoOwner grants).
    val fullAclReport = SchemaWriterPrivileges.verifyFullMatrix(
        projection = acl,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
        migrationRoleName = null,
        readerClosureMode = if (customReadOnlyRole != null) {
            ReaderClosureMode.STRICT_WHITELIST
        } else {
            ReaderClosureMode.ALLOW_SAFE_NON_PRIVILEGED_READERS
        },
    )
    val unexpectedAclDiffs = fullAclReport.allDifferences.filterNot { diff ->
        isExpectedTransitionLAclDiff(
            diff = diff,
            writerRoleName = writerRoleName,
            r8RoOwnerName = catalogOutcome.r8RoOwnerName,
        )
    }
    check(unexpectedAclDiffs.isEmpty()) {
        val preview = unexpectedAclDiffs.take(20).joinToString("; ") {
            "${it.objectType}[${it.objectName}].${it.field}: expected=${it.expected}, actual=${it.actual}"
        }
        "PostgreSQL transition L0/L1 schema '${catalog.schema}' failed PG54 ACL matrix validation " +
            "(writer='$writerRoleName', ${unexpectedAclDiffs.size} unexpected differences): $preview"
    }

    // 5. Verify singleton business data rows (cloud_backend_metadata, cloud_system_policy).
    //    Never query rows of private maintenance table kodex_v24_progress here (P1-02): its structure
    //    and strict non-app ACLs are verified via pg_catalog above; row contents are maintenance-owned.
    connection.withBuiltinSearchPath {
        connection.createStatement().use { stmt ->
            stmt.executeQuery("SELECT 1 FROM $physIdent.cloud_backend_metadata WHERE singleton_key = 1").use { rs ->
                check(rs.next() && !rs.next()) {
                    "Missing or non-unique backend identity in '${catalog.schema}.cloud_backend_metadata'."
                }
            }
            stmt.executeQuery(
                """
                SELECT (SELECT pg_catalog.count(*) FROM $physIdent.cloud_system_policy) = 1
                   AND EXISTS (SELECT FROM $physIdent.cloud_system_policy WHERE singleton IS TRUE)
                """.trimIndent(),
            ).use { rs ->
                check(rs.next() && rs.getBoolean(1)) {
                    "Missing singleton cloud_system_policy row in '${catalog.schema}'."
                }
            }
        }
    }

    return catalogOutcome.phase
}

/**
 * Allows ONLY the exact structural differences intentionally present between target `F` and signed
 * `L0`/`L1`:
 * 1. `schema_version` table/columns/constraints/indexes (still legacy33 `(singleton, version = 33)` —
 *    separately verified by `verifyOfflineDirectPredecessorSchemaVersion`).
 * 2. `agent_commits` `kodex_v24_row_shape_check` constraint + closed CHECK count delta (+1) —
 *    separately verified verbatim for `L0` (`NOT VALID`) vs `L1` (`VALIDATED` + 0 patches).
 * 3. Unexpected `kodex_v24_fence_write` triggers strictly on the 34 business tables — separately
 *    verified verbatim (trigger attributes, same-owner binding, function body, and ACLs).
 */
internal fun isExpectedTransitionLDiff(diff: SchemaDifference): Boolean =
    isExpectedTransitionLDiffFields(
        objectType = diff.objectType,
        objectName = diff.objectName,
        field = diff.field,
        expected = diff.expected,
        actual = diff.actual,
    )

internal fun isExpectedTransitionLAclDiff(
    diff: SchemaDifference,
    writerRoleName: String,
    r8RoOwnerName: String,
): Boolean = isExpectedTransitionLAclDiffFields(
    objectType = diff.objectType,
    objectName = diff.objectName,
    field = diff.field,
    expected = diff.expected,
    actual = diff.actual,
    writerRoleName = writerRoleName,
    r8RoOwnerName = r8RoOwnerName,
)

private fun verifyTransitionLCatalogAndR8(
    connection: Connection,
    physicalSchema: String,
    namespaceOid: Long,
    appSchema: String,
    roSchema: String,
    requiredAllowedVersion: String,
    writerRoleName: String,
    customReadOnlyRole: String?,
): TransitionLCatalogOutcome {
    val physIdent = quotePostgresIdentifier(physicalSchema)

    // 3a. Verify all 34 business tables + exact 2 staging tables exist as ordinary permanent tables,
    //     and no unexpected kodex_v24_* / kodex_expand_* relations or constraints exist in <physical>.
    val expectedTables = TransitionBusinessTableSet + TransitionStagingTables
    val presentTables = HashSet<String>()
    connection.prepareStatement(
        """
        SELECT c.relname::pg_catalog.text
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
          AND c.relkind OPERATOR(pg_catalog.=) 'r'::pg_catalog."char"
          AND c.relpersistence OPERATOR(pg_catalog.=) 'p'::pg_catalog."char"
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) presentTables += rs.getString(1)
        }
    }
    val missingTables = (expectedTables - presentTables).sorted()
    check(missingTables.isEmpty()) {
        "Transition L0/L1 schema '$physicalSchema' is missing required tables: $missingTables."
    }

    verifyTransitionStagingTablesAndClosedV24Objects(
        connection = connection,
        physicalSchema = physicalSchema,
        namespaceOid = namespaceOid,
    )

    // 3b. Verify retired columns, relations, functions, and kodex_expand_* objects are completely absent.
    val retiredRelationsArray = connection.createArrayOf("text", TransitionRetiredRelations.toTypedArray())
    val retiredFunctionsArray = connection.createArrayOf("text", TransitionRetiredFunctions.toTypedArray())
    try {
        connection.prepareStatement(
            """
            SELECT COALESCE(
                (SELECT 'col:' || a.attname::pg_catalog.text
                 FROM pg_catalog.pg_attribute a
                 JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
                 WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                   AND c.relname = 'agents'
                   AND NOT a.attisdropped
                   AND a.attname IN ('turn_open', 'catalog_frontier')
                 LIMIT 1),
                (SELECT 'rel:' || c.relname::pg_catalog.text
                 FROM pg_catalog.pg_class c
                 WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                   AND c.relname = ANY (?::text[])
                 LIMIT 1),
                (SELECT 'fn:' || p.proname::pg_catalog.text
                 FROM pg_catalog.pg_proc p
                 WHERE p.pronamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                   AND (pg_catalog.starts_with(p.proname::pg_catalog.text, 'kodex_expand_')
                        OR p.proname = ANY (?::text[]))
                 LIMIT 1),
                (SELECT 'trg:' || t.tgname::pg_catalog.text
                 FROM pg_catalog.pg_trigger t
                 JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
                 WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                   AND NOT t.tgisinternal
                   AND pg_catalog.starts_with(t.tgname::pg_catalog.text, 'kodex_expand_')
                 LIMIT 1)
            )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, namespaceOid)
            stmt.setLong(2, namespaceOid)
            stmt.setArray(3, retiredRelationsArray)
            stmt.setLong(4, namespaceOid)
            stmt.setArray(5, retiredFunctionsArray)
            stmt.setLong(6, namespaceOid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    val found = rs.getString(1)
                    check(found == null) {
                        "Transition L0/L1 schema '$physicalSchema' still contains retired object '$found'."
                    }
                }
            }
        }
    } finally {
        runCatching { retiredRelationsArray.free() }
        runCatching { retiredFunctionsArray.free() }
    }

    // 3c. Verify 8 target agents indexes valid/ready/live, 6 agents CHECKs + schedules_version_positive validated.
    val newIdxArray = connection.createArrayOf("text", TransitionNewAgentIndexes.toTypedArray())
    val agentChecksArray = connection.createArrayOf("text", TransitionAgentCheckConstraints.toTypedArray())
    try {
        connection.prepareStatement(
            """
            SELECT
                (SELECT pg_catalog.count(*)
                 FROM pg_catalog.pg_index x
                 JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
                 JOIN pg_catalog.pg_class a ON a.oid = x.indrelid
                 WHERE a.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                   AND a.relname = 'agents'
                   AND i.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                   AND i.relname = ANY (?::text[])
                   AND x.indisvalid AND x.indisready AND x.indislive),
                (SELECT pg_catalog.count(*)
                 FROM pg_catalog.pg_constraint k
                 JOIN pg_catalog.pg_class a ON a.oid = k.conrelid
                 WHERE a.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                   AND a.relname = 'agents'
                   AND k.contype = 'c' AND k.convalidated
                   AND k.conname = ANY (?::text[])),
                EXISTS (
                    SELECT 1 FROM pg_catalog.pg_constraint k
                    JOIN pg_catalog.pg_class s ON s.oid = k.conrelid
                    WHERE s.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                      AND s.relname = 'schedules'
                      AND k.conname = 'schedules_version_positive'
                      AND k.contype = 'c' AND k.convalidated
                )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, namespaceOid)
            stmt.setLong(2, namespaceOid)
            stmt.setArray(3, newIdxArray)
            stmt.setLong(4, namespaceOid)
            stmt.setArray(5, agentChecksArray)
            stmt.setLong(6, namespaceOid)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "L0/L1 index/constraint probe returned no row." }
                check(rs.getInt(1) == TransitionNewAgentIndexes.size) {
                    "Transition L0/L1 schema '$physicalSchema' requires ${TransitionNewAgentIndexes.size} valid/ready/live target agents indexes (found ${rs.getInt(1)})."
                }
                check(rs.getInt(2) == TransitionAgentCheckConstraints.size && rs.getBoolean(3)) {
                    "Transition L0/L1 schema '$physicalSchema' has incomplete validated CHECK constraints on agents/schedules."
                }
            }
        }
    } finally {
        runCatching { newIdxArray.free() }
        runCatching { agentChecksArray.free() }
    }

    // 3d. Verify exact require_agent_owner() & agent_history_position() SHA-256 and 5-column trigger binding.
    connection.prepareStatement(
        """
        SELECT
            (SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex')
             FROM pg_catalog.pg_proc p
             WHERE p.pronamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
               AND p.proname = 'require_agent_owner' AND p.pronargs = 0),
            (SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex')
             FROM pg_catalog.pg_proc p
             WHERE p.pronamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
               AND p.proname = 'agent_history_position'
               AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint'),
            EXISTS (
                SELECT 1 FROM pg_catalog.pg_trigger t
                JOIN pg_catalog.pg_class a ON a.oid = t.tgrelid
                WHERE a.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                  AND a.relname = 'agents'
                  AND t.tgname = 'agents_require_owner'
                  AND NOT t.tgisinternal
                  AND t.tgenabled IN ('O', 'A')
                  AND t.tgtype = 23
                  AND (SELECT pg_catalog.array_agg(col.attname::pg_catalog.text ORDER BY col.attname COLLATE "C")
                       FROM pg_catalog.pg_attribute col
                       WHERE col.attrelid = a.oid AND col.attnum = ANY(t.tgattr))
                      = ARRAY['agent_id', 'owner_user_id', 'parent_agent_id', 'root_agent_id', 'tenant_id']::pg_catalog.text[]
            )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.setLong(2, namespaceOid)
        stmt.setLong(3, namespaceOid)
        stmt.executeQuery().use { rs ->
            check(rs.next()) { "L0/L1 core function/trigger probe returned no row." }
            check(rs.getString(1) == RequireAgentOwnerSha256) {
                "Transition L0/L1 require_agent_owner() SHA-256 mismatch (actual=${rs.getString(1)})."
            }
            check(rs.getString(2) == AgentHistoryPositionTargetSha256) {
                "Transition L0/L1 agent_history_position() SHA-256 mismatch (actual=${rs.getString(2)})."
            }
            check(rs.getBoolean(3)) {
                "Transition L0/L1 agents_require_owner 5-column trigger is missing or drifted."
            }
        }
    }

    // 3e. Verify exact patch CASCADE FK (conkey=[commit_id], confkey=[id], ON DELETE CASCADE, NOT VALID)
    //     and agent_commits.kodex_v24_row_shape_check -> L0 vs L1.
    val phase = connection.prepareStatement(
        """
        SELECT
            EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_class cp ON cp.oid = k.conrelid
                JOIN pg_catalog.pg_class cm ON cm.oid = k.confrelid
                WHERE cp.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                  AND cp.relname = 'kodex_v24_commit_patch'
                  AND cm.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                  AND cm.relname = 'agent_commits'
                  AND k.conname = 'kodex_v24_commit_patch_commit_id_fkey'
                  AND k.contype = 'f'
                  AND k.confdeltype = 'c'
                  AND k.confupdtype = 'a'
                  AND k.confmatchtype = 's'
                  AND NOT k.condeferrable
                  AND NOT k.condeferred
                  AND NOT k.convalidated
                  AND (
                      SELECT pg_catalog.array_agg(a.attname::pg_catalog.text ORDER BY u.ord)
                      FROM pg_catalog.unnest(k.conkey) WITH ORDINALITY AS u(attnum, ord)
                      JOIN pg_catalog.pg_attribute a ON a.attrelid = cp.oid AND a.attnum = u.attnum AND NOT a.attisdropped
                  ) = ARRAY['commit_id']::pg_catalog.text[]
                  AND (
                      SELECT pg_catalog.array_agg(a.attname::pg_catalog.text ORDER BY u.ord)
                      FROM pg_catalog.unnest(k.confkey) WITH ORDINALITY AS u(attnum, ord)
                      JOIN pg_catalog.pg_attribute a ON a.attrelid = cm.oid AND a.attnum = u.attnum AND NOT a.attisdropped
                  ) = ARRAY['id']::pg_catalog.text[]
            ),
            (SELECT k.convalidated
             FROM pg_catalog.pg_constraint k
             JOIN pg_catalog.pg_class cm ON cm.oid = k.conrelid
             WHERE cm.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
               AND cm.relname = 'agent_commits'
               AND k.conname = 'kodex_v24_row_shape_check'
               AND k.contype = 'c'),
            (SELECT pg_catalog.pg_get_constraintdef(k.oid, false)
             FROM pg_catalog.pg_constraint k
             JOIN pg_catalog.pg_class cm ON cm.oid = k.conrelid
             WHERE cm.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
               AND cm.relname = 'agent_commits'
               AND k.conname = 'kodex_v24_row_shape_check'
               AND k.contype = 'c')
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.setLong(2, namespaceOid)
        stmt.setLong(3, namespaceOid)
        stmt.setLong(4, namespaceOid)
        stmt.executeQuery().use { rs ->
            check(rs.next()) { "L0/L1 constraint probe returned no row." }
            check(rs.getBoolean(1)) {
                "Transition L0/L1 kodex_v24_commit_patch CASCADE FK (commit_id -> agent_commits.id, NOT VALID) is missing or drifted."
            }
            val validated = rs.getBoolean(2)
            check(!rs.wasNull()) {
                "Transition L0/L1 agent_commits.kodex_v24_row_shape_check is missing."
            }
            val def = rs.getString(3)
            when (evaluateTransitionLRowShapeCheckDef(convalidated = validated, deparsedConstraintDef = def)) {
                "L0" -> KodexRuntimeSchemaPhase.L0
                "L1" -> KodexRuntimeSchemaPhase.L1
                else -> error("Unexpected transition phase classification for kodex_v24_row_shape_check.")
            }
        }
    }

    if (phase == KodexRuntimeSchemaPhase.L1) {
        connection.createStatement().use { stmt ->
            stmt.executeQuery("SELECT EXISTS (SELECT 1 FROM $physIdent.kodex_v24_commit_patch)").use { rs ->
                check(rs.next() && !rs.getBoolean(1)) {
                    "Corrupt L1 state in '$physicalSchema': kodex_v24_row_shape_check is VALIDATED while kodex_v24_commit_patch is non-empty."
                }
            }
        }
    }

    // 3f. Verify both R8 schemas (<schema>_v24_app & <schema>_v24_ro), view columns/options/pg_depend/
    //     definitions, logical functions (signature/proconfig/owner/canonical prosrc SHA-256), dedicated
    //     NOLOGIN RO owner total least-privilege isolation, closed ACLs, and writer/reader separation.
    val r8RoOwnerName = verifyTransitionLR8SchemasAndAcls(
        connection = connection,
        physicalSchema = physicalSchema,
        namespaceOid = namespaceOid,
        appSchema = appSchema,
        roSchema = roSchema,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
    )

    // 3g. Verify all 34 business tables carry exact active kodex_v24_fence_write BEFORE ROW I/U/D
    //     triggers bound to exact same-owner fence functions with verified bodies, search_path, and ACLs.
    verifyTransitionFenceTriggersAndFunctions(
        connection = connection,
        physicalSchema = physicalSchema,
        namespaceOid = namespaceOid,
        requiredAllowedVersion = requiredAllowedVersion,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
        r8RoOwnerName = r8RoOwnerName,
    )

    return TransitionLCatalogOutcome(
        phase = phase,
        r8RoOwnerName = r8RoOwnerName,
    )
}

private fun verifyTransitionStagingTablesAndClosedV24Objects(
    connection: Connection,
    physicalSchema: String,
    namespaceOid: Long,
) {
    // Closed set of kodex_v24_* / kodex_expand_* relations in <physical>.
    val actualV24Relations = HashSet<String>()
    connection.prepareStatement(
        """
        SELECT c.relname::pg_catalog.text
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
          AND (pg_catalog.starts_with(c.relname::pg_catalog.text, 'kodex_v24_')
               OR pg_catalog.starts_with(c.relname::pg_catalog.text, 'kodex_expand_')
               OR pg_catalog.starts_with(c.relname::pg_catalog.text, 'idx_kodex_v24_')
               OR pg_catalog.starts_with(c.relname::pg_catalog.text, 'idx_kodex_expand_'))
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) actualV24Relations += rs.getString(1)
        }
    }
    check(actualV24Relations == TransitionAllowedPhysicalV24Relations) {
        "Transition L0/L1 schema '$physicalSchema' has unexpected kodex_v24*/kodex_expand* relations: " +
            "expected=${TransitionAllowedPhysicalV24Relations.sorted()}, actual=${actualV24Relations.sorted()}."
    }

    // Closed set of kodex_v24_* / kodex_expand_* constraints in <physical>.
    val actualV24Constraints = HashSet<String>()
    connection.prepareStatement(
        """
        SELECT c.relname::pg_catalog.text || '.' || k.conname::pg_catalog.text
        FROM pg_catalog.pg_constraint k
        JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
          AND (pg_catalog.starts_with(k.conname::pg_catalog.text, 'kodex_v24_')
               OR pg_catalog.starts_with(k.conname::pg_catalog.text, 'kodex_expand_'))
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) actualV24Constraints += rs.getString(1)
        }
    }
    check(actualV24Constraints == TransitionAllowedPhysicalV24Constraints) {
        "Transition L0/L1 schema '$physicalSchema' has unexpected kodex_v24*/kodex_expand* constraints: " +
            "expected=${TransitionAllowedPhysicalV24Constraints.sorted()}, actual=${actualV24Constraints.sorted()}."
    }

    // Verify exact columns (order, canonical type, NOT NULL) for both staging tables via pg_catalog only.
    fun verifyExactNonNullColumns(tableName: String, expected: List<Pair<String, String>>) {
        val observed = mutableListOf<Triple<String, String, Boolean>>()
        connection.prepareStatement(
            """
            SELECT a.attname::pg_catalog.text,
                   pg_catalog.format_type(a.atttypid, a.atttypmod)::pg_catalog.text,
                   a.attnotnull
            FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
            WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
              AND c.relname = ?
              AND a.attnum > 0
              AND NOT a.attisdropped
            ORDER BY a.attnum
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, namespaceOid)
            stmt.setString(2, tableName)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    observed += Triple(rs.getString(1), rs.getString(2), rs.getBoolean(3))
                }
            }
        }
        val expectedTriples = expected.map { (name, type) -> Triple(name, type, true) }
        check(observed == expectedTriples) {
            "Transition L0/L1 staging table '$physicalSchema.$tableName' columns drifted: " +
                "expected=$expectedTriples, actual=$observed."
        }
    }
    verifyExactNonNullColumns("kodex_v24_commit_patch", TransitionCommitPatchColumns)
    verifyExactNonNullColumns("kodex_v24_progress", TransitionProgressColumns)

    // Verify PK columns, validated CHECKs, idx_kodex_v24_commit_patch_agent(agent_id, commit_id),
    // and zero RLS/rules/user triggers on both staging tables.
    connection.prepareStatement(
        """
        SELECT
            EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
                WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'kodex_v24_commit_patch'
                  AND k.conname = 'kodex_v24_commit_patch_pkey' AND k.contype = 'p'
                  AND (
                      SELECT pg_catalog.array_agg(a.attname::pg_catalog.text ORDER BY u.ord)
                      FROM pg_catalog.unnest(k.conkey) WITH ORDINALITY AS u(attnum, ord)
                      JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum = u.attnum
                  ) = ARRAY['commit_id']::pg_catalog.text[]
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
                WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'kodex_v24_commit_patch'
                  AND k.conname = 'kodex_v24_commit_patch_nonneg_check' AND k.contype = 'c' AND k.convalidated
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
                WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'kodex_v24_commit_patch'
                  AND k.conname = 'kodex_v24_commit_patch_public_eq_check' AND k.contype = 'c' AND k.convalidated
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_index x
                JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
                JOIN pg_catalog.pg_class c ON c.oid = x.indrelid
                WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'kodex_v24_commit_patch'
                  AND i.relnamespace = ?::pg_catalog.oid AND i.relname = 'idx_kodex_v24_commit_patch_agent'
                  AND x.indisvalid AND x.indisready AND x.indislive
                  AND x.indpred IS NULL AND x.indexprs IS NULL
                  AND (
                      SELECT pg_catalog.array_agg(a.attname::pg_catalog.text ORDER BY u.ord)
                      FROM pg_catalog.unnest(x.indkey::pg_catalog.int2[]) WITH ORDINALITY AS u(attnum, ord)
                      JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum = u.attnum
                      WHERE u.ord <= x.indnkeyatts
                  ) = ARRAY['agent_id', 'commit_id']::pg_catalog.text[]
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
                WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'kodex_v24_progress'
                  AND k.conname = 'kodex_v24_progress_pkey' AND k.contype = 'p'
                  AND (
                      SELECT pg_catalog.array_agg(a.attname::pg_catalog.text ORDER BY u.ord)
                      FROM pg_catalog.unnest(k.conkey) WITH ORDINALITY AS u(attnum, ord)
                      JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum = u.attnum
                  ) = ARRAY['id']::pg_catalog.text[]
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
                WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'kodex_v24_progress'
                  AND k.conname = 'kodex_v24_progress_singleton_check' AND k.contype = 'c' AND k.convalidated
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
                WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'kodex_v24_progress'
                  AND k.conname = 'kodex_v24_progress_nonneg_check' AND k.contype = 'c' AND k.convalidated
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c
                WHERE c.relnamespace = ?::pg_catalog.oid
                  AND c.relname IN ('kodex_v24_commit_patch', 'kodex_v24_progress')
                  AND (c.relrowsecurity OR c.relforcerowsecurity OR c.relhasrules)
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_trigger t
                JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
                WHERE c.relnamespace = ?::pg_catalog.oid
                  AND c.relname IN ('kodex_v24_commit_patch', 'kodex_v24_progress')
                  AND NOT t.tgisinternal
            )
        """.trimIndent(),
    ).use { stmt ->
        for (i in 1..10) stmt.setLong(i, namespaceOid)
        stmt.executeQuery().use { rs ->
            check(rs.next() && rs.getBoolean(1)) {
                "Transition L0/L1 staging tables (kodex_v24_commit_patch / kodex_v24_progress) failed PK/CHECK/index/isolation checks in '$physicalSchema'."
            }
        }
    }
}

private fun verifyTransitionFenceTriggersAndFunctions(
    connection: Connection,
    physicalSchema: String,
    namespaceOid: Long,
    requiredAllowedVersion: String,
    writerRoleName: String,
    customReadOnlyRole: String?,
    r8RoOwnerName: String,
) {
    data class FenceTriggerRow(
        val tableName: String,
        val tableOwnerOid: Long,
        val triggerName: String,
        val enabled: String,
        val tgtype: Int,
        val tgconstraint: Long,
        val hasQual: Boolean,
        val attrCount: Int,
        val nargs: Int,
        val hasTransitionTable: Boolean,
        val deferrable: Boolean,
        val initDeferred: Boolean,
        val fnOid: Long,
        val fnNamespaceOid: Long,
        val fnOwnerOid: Long,
        val fnName: String,
        val fnKind: String,
        val fnSecDef: Boolean,
        val fnRetSet: Boolean,
        val fnNargs: Int,
        val fnArgTypes: String,
        val fnRetType: String,
        val fnLang: String,
        val hasSqlBody: Boolean,
        val proconfigMatches: Boolean,
        val prosrc: String,
    )

    val rows = mutableListOf<FenceTriggerRow>()
    connection.prepareStatement(
        """
        SELECT c.relname::pg_catalog.text,
               c.relowner::pg_catalog.int8,
               t.tgname::pg_catalog.text,
               t.tgenabled::pg_catalog.text,
               t.tgtype::pg_catalog.int4,
               t.tgconstraint::pg_catalog.int8,
               t.tgqual IS NOT NULL,
               COALESCE(pg_catalog.cardinality(t.tgattr), 0)::pg_catalog.int4,
               t.tgnargs::pg_catalog.int4,
               (t.tgoldtable IS NOT NULL OR t.tgnewtable IS NOT NULL),
               t.tgdeferrable,
               t.tginitdeferred,
               p.oid::pg_catalog.int8,
               p.pronamespace::pg_catalog.int8,
               p.proowner::pg_catalog.int8,
               p.proname::pg_catalog.text,
               p.prokind::pg_catalog.text,
               p.prosecdef,
               p.proretset,
               p.pronargs::pg_catalog.int4,
               pg_catalog.oidvectortypes(p.proargtypes)::pg_catalog.text,
               pg_catalog.format_type(p.prorettype, NULL)::pg_catalog.text,
               l.lanname::pg_catalog.text,
               p.prosqlbody IS NOT NULL,
               (p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']::pg_catalog.text[]),
               p.prosrc::pg_catalog.text
        FROM pg_catalog.pg_trigger t
        JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
        JOIN pg_catalog.pg_language l ON l.oid = p.prolang
        WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
          AND NOT t.tgisinternal
          AND (pg_catalog.starts_with(t.tgname::pg_catalog.text, 'kodex_v24_')
               OR pg_catalog.starts_with(t.tgname::pg_catalog.text, 'kodex_expand_'))
        ORDER BY c.relname, t.tgname
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                rows += FenceTriggerRow(
                    tableName = rs.getString(1),
                    tableOwnerOid = rs.getLong(2),
                    triggerName = rs.getString(3),
                    enabled = rs.getString(4),
                    tgtype = rs.getInt(5),
                    tgconstraint = rs.getLong(6),
                    hasQual = rs.getBoolean(7),
                    attrCount = rs.getInt(8),
                    nargs = rs.getInt(9),
                    hasTransitionTable = rs.getBoolean(10),
                    deferrable = rs.getBoolean(11),
                    initDeferred = rs.getBoolean(12),
                    fnOid = rs.getLong(13),
                    fnNamespaceOid = rs.getLong(14),
                    fnOwnerOid = rs.getLong(15),
                    fnName = rs.getString(16),
                    fnKind = rs.getString(17),
                    fnSecDef = rs.getBoolean(18),
                    fnRetSet = rs.getBoolean(19),
                    fnNargs = rs.getInt(20),
                    fnArgTypes = rs.getString(21),
                    fnRetType = rs.getString(22),
                    fnLang = rs.getString(23),
                    hasSqlBody = rs.getBoolean(24),
                    proconfigMatches = rs.getBoolean(25),
                    prosrc = rs.getString(26),
                )
            }
        }
    }

    check(rows.size == TransitionBusinessTables.size) {
        "Transition L0/L1 schema '$physicalSchema' requires exactly ${TransitionBusinessTables.size} kodex_v24_fence_write triggers (found ${rows.size})."
    }
    val coveredTables = rows.map(FenceTriggerRow::tableName).toSet()
    check(coveredTables == TransitionBusinessTableSet) {
        "Transition L0/L1 fence triggers do not match the exact 34 business tables: " +
            "missing=${(TransitionBusinessTableSet - coveredTables).sorted()}, " +
            "extra=${(coveredTables - TransitionBusinessTableSet).sorted()}."
    }

    val distinctTableOwners = rows.map(FenceTriggerRow::tableOwnerOid).toSet()
    val boundFnOids = HashSet<Long>()
    val checkedFnBodies = HashMap<Long, FenceFunctionBodyFacts>()

    for (row in rows) {
        val expectedFnName = if (distinctTableOwners.size == 1) {
            "kodex_v24_fence_write"
        } else {
            "kodex_v24_fence_write_${row.tableOwnerOid}"
        }
        check(
            row.triggerName == "kodex_v24_fence_write" &&
                row.enabled == "O" &&
                row.tgtype == 31 &&
                row.tgconstraint == 0L &&
                !row.hasQual &&
                row.attrCount == 0 &&
                row.nargs == 0 &&
                !row.hasTransitionTable &&
                !row.deferrable &&
                !row.initDeferred,
        ) {
            "Transition L0/L1 fence trigger on '$physicalSchema.${row.tableName}' has invalid definition or WHEN clause."
        }
        check(
            row.fnNamespaceOid == namespaceOid &&
                row.fnOwnerOid == row.tableOwnerOid &&
                row.fnName == expectedFnName &&
                row.fnKind == "f" &&
                !row.fnSecDef &&
                !row.fnRetSet &&
                row.fnNargs == 0 &&
                row.fnArgTypes.isEmpty() &&
                row.fnRetType == "trigger" &&
                row.fnLang == "plpgsql" &&
                !row.hasSqlBody &&
                row.proconfigMatches,
        ) {
            "Transition L0/L1 fence function '${row.fnName}' for '$physicalSchema.${row.tableName}' failed signature, same-owner, or search_path checks."
        }
        boundFnOids += row.fnOid
        checkedFnBodies.getOrPut(row.fnOid) {
            parseAndVerifyFenceFunctionBody(
                prosrc = row.prosrc,
                requiredAllowedVersion = requiredAllowedVersion,
            )
        }
    }

    // Closed set of kodex_v24_* / kodex_expand_* functions in <physical> must equal boundFnOids exactly.
    val actualV24FnOids = HashSet<Long>()
    connection.prepareStatement(
        """
        SELECT p.oid::pg_catalog.int8
        FROM pg_catalog.pg_proc p
        WHERE p.pronamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
          AND (pg_catalog.starts_with(p.proname::pg_catalog.text, 'kodex_v24_')
               OR pg_catalog.starts_with(p.proname::pg_catalog.text, 'kodex_expand_'))
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) actualV24FnOids += rs.getLong(1)
        }
    }
    check(actualV24FnOids == boundFnOids) {
        "Transition L0/L1 schema '$physicalSchema' contains unexpected kodex_v24*/kodex_expand* functions (expected ${boundFnOids.size}, actual ${actualV24FnOids.size})."
    }

    // All fence functions must agree on the same maintenance role, which must exist and must not be
    // granted to RO roles, r8RoOwner, or a non-owner runtime writer.
    val maintUsers = checkedFnBodies.values.map(FenceFunctionBodyFacts::maintenanceUser).toSet()
    check(maintUsers.size == 1) {
        "Transition L0/L1 fence functions disagree on maintenance role: $maintUsers."
    }
    val maintUser = maintUsers.single()
    connection.prepareStatement(
        """
        WITH m AS (
            SELECT r.oid AS maint_oid,
                   (SELECT cm.relowner FROM pg_catalog.pg_class cm
                    WHERE cm.relnamespace = ?::pg_catalog.oid AND cm.relname = 'agent_commits') AS core_owner
            FROM pg_catalog.pg_roles r
            WHERE r.rolname = ?
        ),
        w AS (
            SELECT r.oid AS w_oid, r.rolsuper AS w_super
            FROM pg_catalog.pg_roles r
            WHERE r.rolname = ?
        ),
        r8 AS (
            SELECT r.oid AS r8_oid
            FROM pg_catalog.pg_roles r
            WHERE r.rolname = ?
        )
        SELECT
            EXISTS (SELECT 1 FROM m)
            AND EXISTS (
                SELECT 1 FROM m, w, r8
                WHERE r8.r8_oid <> m.maint_oid
                  AND NOT pg_catalog.pg_has_role(r8.r8_oid, m.maint_oid, 'USAGE')
                  AND (
                      w.w_super
                      OR pg_catalog.pg_has_role(w.w_oid, m.core_owner, 'USAGE')
                      OR (w.w_oid <> m.maint_oid AND NOT pg_catalog.pg_has_role(w.w_oid, m.maint_oid, 'USAGE'))
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_roles rdr
                      WHERE (rdr.rolname = ? OR (?::pg_catalog.text IS NOT NULL AND rdr.rolname = ?))
                        AND (rdr.oid = m.maint_oid OR pg_catalog.pg_has_role(rdr.oid, m.maint_oid, 'USAGE'))
                  )
            )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.setString(2, maintUser)
        stmt.setString(3, writerRoleName)
        stmt.setString(4, r8RoOwnerName)
        stmt.setString(5, DefaultReadOnlyRoleName)
        stmt.setString(6, customReadOnlyRole)
        stmt.setString(7, customReadOnlyRole)
        stmt.executeQuery().use { rs ->
            check(rs.next() && rs.getBoolean(1)) {
                "Transition L0/L1 fence maintenance role '$maintUser' is missing or reachable by an unprivileged runtime/RO role."
            }
        }
    }

    // Verify every fence function has zero PUBLIC EXECUTE, zero is_grantable, zero non-owner ACL
    // grantees, and zero effective EXECUTE for r8RoOwner, RO roles, or non-owner writer.
    for (fnOid in boundFnOids) {
        connection.prepareStatement(
            """
            SELECT
                NOT pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE')
                AND NOT pg_catalog.has_function_privilege((SELECT r.oid FROM pg_catalog.pg_roles r WHERE r.rolname = ?), p.oid, 'EXECUTE')
                AND NOT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_roles rdr
                    WHERE (rdr.rolname = ? OR (?::pg_catalog.text IS NOT NULL AND rdr.rolname = ?))
                      AND pg_catalog.has_function_privilege(rdr.oid, p.oid, 'EXECUTE')
                )
                AND (
                    pg_catalog.pg_has_role((SELECT r.oid FROM pg_catalog.pg_roles r WHERE r.rolname = ?), p.proowner, 'USAGE')
                    OR NOT pg_catalog.has_function_privilege((SELECT r.oid FROM pg_catalog.pg_roles r WHERE r.rolname = ?), p.oid, 'EXECUTE')
                )
                AND NOT EXISTS (
                    SELECT 1
                    FROM pg_catalog.aclexplode(COALESCE(p.proacl, pg_catalog.acldefault('f', p.proowner))) AS a
                    WHERE a.is_grantable
                       OR a.grantee = 0::pg_catalog.oid
                       OR NOT pg_catalog.pg_has_role(a.grantee, p.proowner, 'USAGE')
                )
            FROM pg_catalog.pg_proc p
            WHERE p.oid = ?::pg_catalog.oid
            """.trimIndent(),
        ).use { stmt ->
            stmt.setString(1, r8RoOwnerName)
            stmt.setString(2, DefaultReadOnlyRoleName)
            stmt.setString(3, customReadOnlyRole)
            stmt.setString(4, customReadOnlyRole)
            stmt.setString(5, writerRoleName)
            stmt.setString(6, writerRoleName)
            stmt.setLong(7, fnOid)
            stmt.executeQuery().use { rs ->
                check(rs.next() && rs.getBoolean(1)) {
                    "Transition L0/L1 fence function oid=$fnOid in '$physicalSchema' has forbidden PUBLIC, grantable, or non-owner EXECUTE privilege."
                }
            }
        }
    }
}

private fun verifyTransitionLR8SchemasAndAcls(
    connection: Connection,
    physicalSchema: String,
    namespaceOid: Long,
    appSchema: String,
    roSchema: String,
    writerRoleName: String,
    customReadOnlyRole: String?,
): String {
    var appNsOid = 0L
    var roNsOid = 0L
    var physSqlIdent = ""
    var appSqlIdent = ""
    var roSqlIdent = ""
    connection.prepareStatement(
        """
        SELECT n.nspname::pg_catalog.text,
               n.oid::pg_catalog.int8,
               pg_catalog.quote_ident(n.nspname::pg_catalog.text)::pg_catalog.text
        FROM pg_catalog.pg_namespace n
        WHERE n.nspname IN (?, ?, ?)
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, physicalSchema)
        stmt.setString(2, appSchema)
        stmt.setString(3, roSchema)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                when (rs.getString(1)) {
                    physicalSchema -> physSqlIdent = rs.getString(3)
                    appSchema -> {
                        appNsOid = rs.getLong(2)
                        appSqlIdent = rs.getString(3)
                    }
                    roSchema -> {
                        roNsOid = rs.getLong(2)
                        roSqlIdent = rs.getString(3)
                    }
                }
            }
        }
    }
    check(appNsOid > 0L && roNsOid > 0L && physSqlIdent.isNotEmpty()) {
        "Transition L0/L1 schema '$physicalSchema' is missing R8 schema(s) ($appSchema / $roSchema)."
    }
    check(
        connection.isTrustedSchemaNamespace(appNsOid, appSchema) &&
            connection.isTrustedSchemaNamespace(roNsOid, roSchema),
    ) {
        "R8 schemas '$appSchema' / '$roSchema' are not trusted namespaces."
    }

    // Verify exact 2 views + 3 functions in <schema>_v24_app and <schema>_v24_ro (no extra relations,
    // sequences, or functions), view options, non-updatability, and single dedicated NOLOGIN RO owner.
    var r8RoOwnerOid = 0L
    var r8RoOwnerName = ""
    var coreOwnerOid = 0L
    connection.prepareStatement(
        """
        SELECT
            (SELECT pg_catalog.count(*) FROM pg_catalog.pg_class c
             WHERE c.relnamespace = ?::pg_catalog.oid AND c.relkind = 'v'
               AND c.relname IN ('agent_commits', 'agent_timeline_preview_view')
               AND c.reloptions @> ARRAY['security_invoker=true', 'security_barrier=true']::pg_catalog.text[]
               AND (pg_catalog.pg_relation_is_updatable(c.oid, false) & 28) = 0),
            (SELECT pg_catalog.count(*) FROM pg_catalog.pg_class c
             WHERE c.relnamespace = ?::pg_catalog.oid AND c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')),
            (SELECT pg_catalog.count(*) FROM pg_catalog.pg_proc p
             WHERE p.pronamespace = ?::pg_catalog.oid AND NOT p.prosecdef
               AND (
                   (p.proname = 'kodex_v24_patch_mismatch' AND pg_catalog.oidvectortypes(p.proargtypes) = '')
                   OR (p.proname = 'agent_history_position' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint')
                   OR (p.proname = 'agent_history_frontier' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint')
               )),
            (SELECT pg_catalog.count(*) FROM pg_catalog.pg_proc p WHERE p.pronamespace = ?::pg_catalog.oid),
            (SELECT pg_catalog.count(*) FROM pg_catalog.pg_class c
             WHERE c.relnamespace = ?::pg_catalog.oid AND c.relkind = 'v'
               AND c.relname IN ('agent_commits', 'agent_timeline_preview_view')
               AND c.reloptions @> ARRAY['security_barrier=true']::pg_catalog.text[]
               AND NOT ('security_invoker=true' = ANY(COALESCE(c.reloptions, ARRAY[]::pg_catalog.text[])))
               AND (pg_catalog.pg_relation_is_updatable(c.oid, false) & 28) = 0),
            (SELECT pg_catalog.count(*) FROM pg_catalog.pg_class c
             WHERE c.relnamespace = ?::pg_catalog.oid AND c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')),
            (SELECT pg_catalog.count(*) FROM pg_catalog.pg_proc p
             WHERE p.pronamespace = ?::pg_catalog.oid AND NOT p.prosecdef
               AND (
                   (p.proname = 'kodex_v24_patch_mismatch' AND pg_catalog.oidvectortypes(p.proargtypes) = '')
                   OR (p.proname = 'agent_history_position' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint')
                   OR (p.proname = 'agent_history_frontier' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint')
               )),
            (SELECT pg_catalog.count(*) FROM pg_catalog.pg_proc p WHERE p.pronamespace = ?::pg_catalog.oid),
            (SELECT pg_catalog.count(DISTINCT c.relowner) FROM pg_catalog.pg_class c
             WHERE c.relnamespace = ?::pg_catalog.oid AND c.relkind = 'v'),
            (SELECT r.oid::pg_catalog.int8 FROM pg_catalog.pg_class c
             JOIN pg_catalog.pg_roles r ON r.oid = c.relowner
             WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'agent_commits' AND c.relkind = 'v'),
            (SELECT r.rolname::pg_catalog.text FROM pg_catalog.pg_class c
             JOIN pg_catalog.pg_roles r ON r.oid = c.relowner
             WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'agent_commits' AND c.relkind = 'v'),
            (SELECT cm.relowner::pg_catalog.int8 FROM pg_catalog.pg_class cm
             WHERE cm.relnamespace = ?::pg_catalog.oid AND cm.relname = 'agent_commits' AND cm.relkind = 'r')
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, appNsOid)
        stmt.setLong(2, appNsOid)
        stmt.setLong(3, appNsOid)
        stmt.setLong(4, appNsOid)
        stmt.setLong(5, roNsOid)
        stmt.setLong(6, roNsOid)
        stmt.setLong(7, roNsOid)
        stmt.setLong(8, roNsOid)
        stmt.setLong(9, roNsOid)
        stmt.setLong(10, roNsOid)
        stmt.setLong(11, roNsOid)
        stmt.setLong(12, namespaceOid)
        stmt.executeQuery().use { rs ->
            check(rs.next()) { "R8 logical object probe returned no row." }
            check(rs.getInt(1) == 2 && rs.getInt(2) == 2 && rs.getInt(3) == 3 && rs.getInt(4) == 3) {
                "R8 app schema '$appSchema' must contain exactly the 2 invoker+barrier views and 3 logical functions."
            }
            check(rs.getInt(5) == 2 && rs.getInt(6) == 2 && rs.getInt(7) == 3 && rs.getInt(8) == 3 && rs.getInt(9) == 1) {
                "R8 ro schema '$roSchema' must contain exactly the 2 barrier views (single dedicated owner) and 3 logical functions."
            }
            r8RoOwnerOid = rs.getLong(10)
            r8RoOwnerName = rs.getString(11).orEmpty()
            coreOwnerOid = rs.getLong(12)
        }
    }
    check(r8RoOwnerOid > 0L && r8RoOwnerName.isNotBlank() && coreOwnerOid > 0L) {
        "Unable to resolve R8 RO view owner or physical agent_commits owner in '$physicalSchema'."
    }

    // Verify exact ordered view columns, pg_rewrite (_RETURN) pg_depend OID bindings, and exact
    // semantic view definitions for all 4 R8 views (<app> and <ro>).
    verifyTransitionLR8ViewsAndFunctions(
        connection = connection,
        physicalSchema = physicalSchema,
        namespaceOid = namespaceOid,
        appSchema = appSchema,
        appNsOid = appNsOid,
        roSchema = roSchema,
        roNsOid = roNsOid,
        physSqlIdent = physSqlIdent,
        appSqlIdent = appSqlIdent,
        roSqlIdent = roSqlIdent,
        coreOwnerOid = coreOwnerOid,
        r8RoOwnerOid = r8RoOwnerOid,
    )

    // Verify dedicated R8 RO owner is NOLOGIN, non-privileged, has zero role memberships, and holds
    // ONLY the minimal grants across ALL relations, sequences, and functions in <physical>/<app>/<ro>.
    connection.prepareStatement(
        """
        WITH privs AS (
            SELECT 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                   CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END AS non_select,
                   'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                   CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END AS all_tbl
        )
        SELECT
            NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls OR r.rolcanlogin)
            AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members m WHERE m.member = r.oid)
            AND pg_catalog.has_schema_privilege(r.oid, ?::pg_catalog.oid, 'USAGE')
            AND NOT pg_catalog.has_schema_privilege(r.oid, ?::pg_catalog.oid, 'CREATE')
            AND NOT pg_catalog.has_schema_privilege(r.oid, ?::pg_catalog.oid, 'USAGE,CREATE')
            AND pg_catalog.has_schema_privilege(r.oid, ?::pg_catalog.oid, 'USAGE')
            AND NOT pg_catalog.has_schema_privilege(r.oid, ?::pg_catalog.oid, 'CREATE')
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c, privs
                WHERE c.relnamespace = ?::pg_catalog.oid
                  AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
                  AND (
                      (c.relname IN ('agents', 'agent_commits', 'kodex_v24_commit_patch')
                       AND (
                           NOT pg_catalog.has_table_privilege(r.oid, c.oid, 'SELECT')
                           OR pg_catalog.has_table_privilege(r.oid, c.oid, privs.non_select)
                           OR pg_catalog.has_any_column_privilege(r.oid, c.oid, 'INSERT,UPDATE,REFERENCES')
                       ))
                      OR (c.relname NOT IN ('agents', 'agent_commits', 'kodex_v24_commit_patch')
                          AND (
                              pg_catalog.has_table_privilege(r.oid, c.oid, privs.all_tbl)
                              OR pg_catalog.has_any_column_privilege(r.oid, c.oid, 'SELECT,INSERT,UPDATE,REFERENCES')
                          ))
                  )
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c, privs
                WHERE c.relnamespace = ?::pg_catalog.oid
                  AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
                  AND CASE
                      WHEN c.relkind IN ('r', 'p', 'v', 'm', 'f') THEN
                          pg_catalog.has_table_privilege(r.oid, c.oid, privs.all_tbl)
                          OR pg_catalog.has_any_column_privilege(r.oid, c.oid, 'SELECT,INSERT,UPDATE,REFERENCES')
                      ELSE FALSE
                  END
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c
                WHERE c.relnamespace IN (?::pg_catalog.oid, ?::pg_catalog.oid, ?::pg_catalog.oid)
                  AND c.relkind = 'S'
                  AND CASE
                      WHEN c.relkind = 'S' THEN pg_catalog.has_sequence_privilege(r.oid, c.oid, 'USAGE,SELECT,UPDATE')
                      ELSE FALSE
                  END
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_proc p
                WHERE p.pronamespace = ?::pg_catalog.oid
                  AND (
                      (
                          (
                              (p.proname = 'agent_sql_owner_token' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text')
                              OR (p.proname = 'is_public_agent_commit' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text, jsonb')
                          )
                          AND NOT pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE')
                      )
                      OR (
                          NOT (
                              (p.proname = 'agent_sql_owner_token' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text')
                              OR (p.proname = 'is_public_agent_commit' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text, jsonb')
                          )
                          AND pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE')
                      )
                  )
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_proc p
                WHERE p.pronamespace = ?::pg_catalog.oid
                  AND pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE')
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_proc p
                WHERE p.pronamespace = ?::pg_catalog.oid
                  AND (
                      (p.proname = 'kodex_v24_patch_mismatch' AND pg_catalog.oidvectortypes(p.proargtypes) = ''
                       AND NOT pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE'))
                      OR (NOT (p.proname = 'kodex_v24_patch_mismatch' AND pg_catalog.oidvectortypes(p.proargtypes) = '')
                          AND pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE'))
                  )
            )
        FROM pg_catalog.pg_roles r
        WHERE r.oid = ?::pg_catalog.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.setLong(2, namespaceOid)
        stmt.setLong(3, appNsOid)
        stmt.setLong(4, roNsOid)
        stmt.setLong(5, roNsOid)
        stmt.setLong(6, namespaceOid)
        stmt.setLong(7, appNsOid)
        stmt.setLong(8, namespaceOid)
        stmt.setLong(9, appNsOid)
        stmt.setLong(10, roNsOid)
        stmt.setLong(11, namespaceOid)
        stmt.setLong(12, appNsOid)
        stmt.setLong(13, roNsOid)
        stmt.setLong(14, r8RoOwnerOid)
        stmt.executeQuery().use { rs ->
            check(rs.next() && rs.getBoolean(1)) {
                "R8 RO view owner '$r8RoOwnerName' holds forbidden or excess privileges in '$physicalSchema'."
            }
        }
    }

    // Verify PUBLIC has ZERO privileges, ZERO is_grantable entries exist, and non-PUBLIC aclexplode
    // grantee closure holds across <app>, <ro>, kodex_v24_commit_patch, and kodex_v24_progress.
    verifyTransitionAclsPublicGrantableAndClosure(
        connection = connection,
        physicalSchema = physicalSchema,
        namespaceOid = namespaceOid,
        appNsOid = appNsOid,
        roNsOid = roNsOid,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
        r8RoOwnerOid = r8RoOwnerOid,
    )

    // Verify writer role (app_role) has USAGE/SELECT/EXECUTE on <schema>_v24_app, exact individual
    // SELECT+INSERT+UPDATE+DELETE on physical agent_commits, SELECT-only on kodex_v24_commit_patch,
    // ZERO privileges on kodex_v24_progress (when non-owner), and ZERO physical preview/history bypass.
    connection.prepareStatement(
        """
        WITH privs AS (
            SELECT 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                   CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END AS non_select,
                   'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                   CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END AS all_tbl
        ),
        w AS (
            SELECT r.oid AS w_oid,
                   cm.oid AS cm_oid,
                   cm.relowner AS core_owner,
                   pv.oid AS phys_preview_oid,
                   cp.oid AS patch_oid,
                   cp.relowner AS patch_owner,
                   pr.oid AS progress_oid,
                   pr.relowner AS progress_owner,
                   fp.oid AS phys_pos_oid,
                   ff.oid AS phys_frontier_oid
            FROM pg_catalog.pg_roles r
            JOIN pg_catalog.pg_class cm ON cm.relnamespace = ?::pg_catalog.oid AND cm.relname = 'agent_commits'
            JOIN pg_catalog.pg_class pv ON pv.relnamespace = ?::pg_catalog.oid AND pv.relname = 'agent_timeline_preview_view'
            JOIN pg_catalog.pg_class cp ON cp.relnamespace = ?::pg_catalog.oid AND cp.relname = 'kodex_v24_commit_patch'
            JOIN pg_catalog.pg_class pr ON pr.relnamespace = ?::pg_catalog.oid AND pr.relname = 'kodex_v24_progress'
            JOIN pg_catalog.pg_proc fp ON fp.pronamespace = ?::pg_catalog.oid AND fp.proname = 'agent_history_position'
                AND pg_catalog.pg_get_function_identity_arguments(fp.oid) = 'target integer, through_index bigint'
            JOIN pg_catalog.pg_proc ff ON ff.pronamespace = ?::pg_catalog.oid AND ff.proname = 'agent_history_frontier'
                AND pg_catalog.pg_get_function_identity_arguments(ff.oid) = 'target integer, through_index bigint'
            WHERE r.rolname = ?
        )
        SELECT
            pg_catalog.has_schema_privilege(w.w_oid, ?::pg_catalog.oid, 'USAGE')
            AND pg_catalog.has_table_privilege(w.w_oid, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'agent_commits'), 'SELECT')
            AND pg_catalog.has_table_privilege(w.w_oid, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'agent_timeline_preview_view'), 'SELECT')
            AND pg_catalog.has_function_privilege(w.w_oid, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ?::pg_catalog.oid AND p.proname = 'kodex_v24_patch_mismatch' AND pg_catalog.oidvectortypes(p.proargtypes) = ''), 'EXECUTE')
            AND pg_catalog.has_function_privilege(w.w_oid, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ?::pg_catalog.oid AND p.proname = 'agent_history_position' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint'), 'EXECUTE')
            AND pg_catalog.has_function_privilege(w.w_oid, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ?::pg_catalog.oid AND p.proname = 'agent_history_frontier' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint'), 'EXECUTE')
            AND pg_catalog.has_table_privilege(w.w_oid, w.cm_oid, 'SELECT')
            AND pg_catalog.has_table_privilege(w.w_oid, w.cm_oid, 'INSERT')
            AND pg_catalog.has_table_privilege(w.w_oid, w.cm_oid, 'UPDATE')
            AND pg_catalog.has_table_privilege(w.w_oid, w.cm_oid, 'DELETE')
            AND pg_catalog.has_table_privilege(w.w_oid, w.patch_oid, 'SELECT')
            AND (
                pg_catalog.pg_has_role(w.w_oid, w.patch_owner, 'USAGE')
                OR (
                    NOT pg_catalog.has_table_privilege(w.w_oid, w.patch_oid, privs.non_select)
                    AND NOT pg_catalog.has_any_column_privilege(w.w_oid, w.patch_oid, 'INSERT,UPDATE,REFERENCES')
                )
            )
            AND (
                pg_catalog.pg_has_role(w.w_oid, w.progress_owner, 'USAGE')
                OR (
                    NOT pg_catalog.has_table_privilege(w.w_oid, w.progress_oid, privs.all_tbl)
                    AND NOT pg_catalog.has_any_column_privilege(w.w_oid, w.progress_oid, 'SELECT,INSERT,UPDATE,REFERENCES')
                )
            )
            AND (
                pg_catalog.pg_has_role(w.w_oid, w.core_owner, 'USAGE')
                OR (
                    NOT pg_catalog.has_schema_privilege(w.w_oid, ?::pg_catalog.oid, 'CREATE')
                    AND NOT pg_catalog.has_table_privilege(w.w_oid, w.phys_preview_oid, privs.all_tbl)
                    AND NOT pg_catalog.has_function_privilege(w.w_oid, w.phys_pos_oid, 'EXECUTE')
                    AND NOT pg_catalog.has_function_privilege(w.w_oid, w.phys_frontier_oid, 'EXECUTE')
                )
            )
        FROM w, privs
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.setLong(2, namespaceOid)
        stmt.setLong(3, namespaceOid)
        stmt.setLong(4, namespaceOid)
        stmt.setLong(5, namespaceOid)
        stmt.setLong(6, namespaceOid)
        stmt.setString(7, writerRoleName)
        stmt.setLong(8, appNsOid)
        stmt.setLong(9, appNsOid)
        stmt.setLong(10, appNsOid)
        stmt.setLong(11, appNsOid)
        stmt.setLong(12, appNsOid)
        stmt.setLong(13, appNsOid)
        stmt.setLong(14, appNsOid)
        stmt.executeQuery().use { rs ->
            check(rs.next() && rs.getBoolean(1)) {
                "Writer role '$writerRoleName' does not satisfy L0/L1 R8 app schema, staging-table, and physical-bypass ACLs in '$physicalSchema'."
            }
        }
    }

    // Verify default kodex_sql_ro (when present) and optional customReadOnlyRole satisfy strict L0/L1 RO ACLs.
    val readerRolesToVerify = buildSet {
        connection.prepareStatement("SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = ?").use { stmt ->
            stmt.setString(1, DefaultReadOnlyRoleName)
            stmt.executeQuery().use { rs -> if (rs.next()) add(DefaultReadOnlyRoleName) }
        }
        if (customReadOnlyRole != null) add(customReadOnlyRole)
    }
    for (readerRole in readerRolesToVerify) {
        verifySingleReadOnlyRoleInTransitionL(
            connection = connection,
            physicalSchema = physicalSchema,
            namespaceOid = namespaceOid,
            appNsOid = appNsOid,
            roNsOid = roNsOid,
            roleName = readerRole,
        )
    }

    return r8RoOwnerName
}

private fun verifyTransitionLR8ViewsAndFunctions(
    connection: Connection,
    physicalSchema: String,
    namespaceOid: Long,
    appSchema: String,
    appNsOid: Long,
    roSchema: String,
    roNsOid: Long,
    physSqlIdent: String,
    appSqlIdent: String,
    roSqlIdent: String,
    coreOwnerOid: Long,
    r8RoOwnerOid: Long,
) {
    // 1. Ordered columns on all 4 R8 views.
    fun verifyViewColumns(schemaOid: Long, schemaLabel: String, viewName: String, expected: List<Pair<String, String>>) {
        val observed = mutableListOf<Pair<String, String>>()
        connection.prepareStatement(
            """
            SELECT a.attname::pg_catalog.text,
                   pg_catalog.format_type(a.atttypid, a.atttypmod)::pg_catalog.text
            FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
            WHERE c.relnamespace = ?::pg_catalog.oid
              AND c.relname = ?
              AND c.relkind = 'v'
              AND a.attnum > 0
              AND NOT a.attisdropped
            ORDER BY a.attnum
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, schemaOid)
            stmt.setString(2, viewName)
            stmt.executeQuery().use { rs ->
                while (rs.next()) observed += rs.getString(1) to rs.getString(2)
            }
        }
        check(observed == expected) {
            "Transition L0/L1 R8 view '$schemaLabel.$viewName' columns drifted: expected=$expected, actual=$observed."
        }
    }
    verifyViewColumns(appNsOid, appSchema, "agent_commits", TransitionR8CommitsViewColumns)
    verifyViewColumns(appNsOid, appSchema, "agent_timeline_preview_view", TransitionR8PreviewViewColumns)
    verifyViewColumns(roNsOid, roSchema, "agent_commits", TransitionR8CommitsViewColumns)
    verifyViewColumns(roNsOid, roSchema, "agent_timeline_preview_view", TransitionR8PreviewViewColumns)

    // 2. Exact pg_rewrite (_RETURN) pg_depend OID bindings, ownership, and pg_get_viewdef(oid, false).
    var appCommitsDef = ""
    var appPreviewDef = ""
    var roCommitsDef = ""
    var roPreviewDef = ""
    connection.prepareStatement(
        """
        WITH ids AS (
            SELECT
                (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'agent_commits' AND c.relkind = 'r') AS phys_commits,
                (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'kodex_v24_commit_patch' AND c.relkind = 'r') AS phys_patch,
                (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ?::pg_catalog.oid AND p.proname = 'is_public_agent_commit' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text, jsonb') AS fn_public,
                (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'agent_commits' AND c.relkind = 'v') AS app_commits,
                (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'agent_timeline_preview_view' AND c.relkind = 'v') AS app_preview,
                (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ?::pg_catalog.oid AND p.proname = 'kodex_v24_patch_mismatch' AND pg_catalog.oidvectortypes(p.proargtypes) = '') AS app_mismatch,
                (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'agent_commits' AND c.relkind = 'v') AS ro_commits,
                (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ?::pg_catalog.oid AND c.relname = 'agent_timeline_preview_view' AND c.relkind = 'v') AS ro_preview,
                (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ?::pg_catalog.oid AND p.proname = 'kodex_v24_patch_mismatch' AND pg_catalog.oidvectortypes(p.proargtypes) = '') AS ro_mismatch
        )
        SELECT
            (SELECT c.relowner = ?::pg_catalog.oid FROM pg_catalog.pg_class c WHERE c.oid = ids.app_commits)
            AND (SELECT c.relowner = ?::pg_catalog.oid FROM pg_catalog.pg_class c WHERE c.oid = ids.app_preview)
            AND (SELECT c.relowner = ?::pg_catalog.oid FROM pg_catalog.pg_class c WHERE c.oid = ids.ro_commits)
            AND (SELECT c.relowner = ?::pg_catalog.oid FROM pg_catalog.pg_class c WHERE c.oid = ids.ro_preview)
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.app_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass AND d.refobjid = ids.phys_commits
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.app_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass AND d.refobjid = ids.phys_patch
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.app_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass AND d.refobjid = ids.app_mismatch
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.app_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
                  AND d.refobjid NOT IN (ids.app_commits, ids.phys_commits, ids.phys_patch)
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                JOIN pg_catalog.pg_proc dp ON dp.oid = d.refobjid
                WHERE rw.ev_class = ids.app_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                  AND dp.pronamespace <> 'pg_catalog'::pg_catalog.regnamespace
                  AND d.refobjid <> ids.app_mismatch
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.app_preview AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass AND d.refobjid = ids.app_commits
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.app_preview AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
                  AND d.refobjid NOT IN (ids.app_preview, ids.app_commits)
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.app_preview AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass AND d.refobjid = ids.fn_public
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                JOIN pg_catalog.pg_proc dp ON dp.oid = d.refobjid
                WHERE rw.ev_class = ids.app_preview AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                  AND dp.pronamespace <> 'pg_catalog'::pg_catalog.regnamespace
                  AND d.refobjid <> ids.fn_public
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.ro_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass AND d.refobjid = ids.phys_commits
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.ro_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass AND d.refobjid = ids.phys_patch
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.ro_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass AND d.refobjid = ids.ro_mismatch
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.ro_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass AND d.refobjid = ids.fn_public
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.ro_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
                  AND d.refobjid NOT IN (ids.ro_commits, ids.phys_commits, ids.phys_patch)
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                JOIN pg_catalog.pg_proc dp ON dp.oid = d.refobjid
                WHERE rw.ev_class = ids.ro_commits AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                  AND dp.pronamespace <> 'pg_catalog'::pg_catalog.regnamespace
                  AND d.refobjid NOT IN (ids.ro_mismatch, ids.fn_public)
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.ro_preview AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass AND d.refobjid = ids.ro_commits
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.ro_preview AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
                  AND d.refobjid NOT IN (ids.ro_preview, ids.ro_commits)
            )
            AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                WHERE rw.ev_class = ids.ro_preview AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass AND d.refobjid = ids.fn_public
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_rewrite rw JOIN pg_catalog.pg_depend d
                ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                JOIN pg_catalog.pg_proc dp ON dp.oid = d.refobjid
                WHERE rw.ev_class = ids.ro_preview AND rw.rulename = '_RETURN'
                  AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                  AND dp.pronamespace <> 'pg_catalog'::pg_catalog.regnamespace
                  AND d.refobjid <> ids.fn_public
            ),
            pg_catalog.pg_get_viewdef(ids.app_commits, false),
            pg_catalog.pg_get_viewdef(ids.app_preview, false),
            pg_catalog.pg_get_viewdef(ids.ro_commits, false),
            pg_catalog.pg_get_viewdef(ids.ro_preview, false)
        FROM ids
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.setLong(2, namespaceOid)
        stmt.setLong(3, namespaceOid)
        stmt.setLong(4, appNsOid)
        stmt.setLong(5, appNsOid)
        stmt.setLong(6, appNsOid)
        stmt.setLong(7, roNsOid)
        stmt.setLong(8, roNsOid)
        stmt.setLong(9, roNsOid)
        stmt.setLong(10, coreOwnerOid)
        stmt.setLong(11, coreOwnerOid)
        stmt.setLong(12, r8RoOwnerOid)
        stmt.setLong(13, r8RoOwnerOid)
        stmt.executeQuery().use { rs ->
            check(rs.next() && rs.getBoolean(1)) {
                "Transition L0/L1 R8 views in '$appSchema' / '$roSchema' failed ownership or pg_depend binding checks."
            }
            appCommitsDef = rs.getString(2).orEmpty()
            appPreviewDef = rs.getString(3).orEmpty()
            roCommitsDef = rs.getString(4).orEmpty()
            roPreviewDef = rs.getString(5).orEmpty()
        }
    }

    verifyTransitionLR8ViewDefinition(TransitionLR8ViewKind.AppCommits, appCommitsDef, physSqlIdent, appSqlIdent)
    verifyTransitionLR8ViewDefinition(TransitionLR8ViewKind.AppPreview, appPreviewDef, physSqlIdent, appSqlIdent)
    verifyTransitionLR8ViewDefinition(TransitionLR8ViewKind.RoCommits, roCommitsDef, physSqlIdent, roSqlIdent)
    verifyTransitionLR8ViewDefinition(TransitionLR8ViewKind.RoPreview, roPreviewDef, physSqlIdent, roSqlIdent)

    // 3. Exact verification of all 6 R8 logical functions (owner, signature, volatility/parallel,
    //    NOT prosecdef, prosqlbody IS NULL, exact search_path proconfig, and canonical prosrc SHA-256).
    fun verifyLogicalSchemaFunctions(logicalNsOid: Long, logicalSchema: String, logicalSqlIdent: String) {
        val expectedHistorySearchPath = "search_path=$logicalSqlIdent, $physSqlIdent, pg_catalog, pg_temp"
        connection.prepareStatement(
            """
            SELECT
                EXISTS (
                    SELECT 1 FROM pg_catalog.pg_proc p
                    JOIN pg_catalog.pg_language l ON l.oid = p.prolang
                    WHERE p.pronamespace = ?::pg_catalog.oid
                      AND p.proname = 'kodex_v24_patch_mismatch'
                      AND pg_catalog.oidvectortypes(p.proargtypes) = ''
                      AND p.prokind = 'f' AND NOT p.prosecdef AND NOT p.proretset
                      AND p.provolatile = 's' AND p.proparallel = 's'
                      AND p.proowner = ?::pg_catalog.oid
                      AND l.lanname = 'plpgsql'
                      AND pg_catalog.format_type(p.prorettype, NULL) = 'jsonb'
                      AND p.prosqlbody IS NULL
                      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']::pg_catalog.text[]
                      AND pg_catalog.encode(
                          pg_catalog.sha256(
                              pg_catalog.convert_to(
                                  pg_catalog.btrim(pg_catalog.regexp_replace(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), '[[:space:]]+', ' ', 'g')),
                                  'UTF8'
                              )
                          ),
                          'hex'
                      ) = ?
                )
                AND EXISTS (
                    SELECT 1 FROM pg_catalog.pg_proc p
                    JOIN pg_catalog.pg_language l ON l.oid = p.prolang
                    WHERE p.pronamespace = ?::pg_catalog.oid
                      AND p.proname = 'agent_history_position'
                      AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint'
                      AND p.prokind = 'f' AND NOT p.prosecdef AND p.proretset
                      AND p.provolatile = 's' AND p.proparallel = 's'
                      AND p.proowner = ?::pg_catalog.oid
                      AND l.lanname = 'sql'
                      AND pg_catalog.format_type(p.prorettype, NULL) = 'record'
                      AND p.prosqlbody IS NULL
                      AND p.proconfig = ARRAY[?::pg_catalog.text]
                      AND pg_catalog.encode(
                          pg_catalog.sha256(
                              pg_catalog.convert_to(
                                  pg_catalog.btrim(pg_catalog.regexp_replace(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), '[[:space:]]+', ' ', 'g')),
                                  'UTF8'
                              )
                          ),
                          'hex'
                      ) = ?
                )
                AND EXISTS (
                    SELECT 1 FROM pg_catalog.pg_proc p
                    JOIN pg_catalog.pg_language l ON l.oid = p.prolang
                    WHERE p.pronamespace = ?::pg_catalog.oid
                      AND p.proname = 'agent_history_frontier'
                      AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint'
                      AND p.prokind = 'f' AND NOT p.prosecdef AND NOT p.proretset
                      AND p.provolatile = 's' AND p.proparallel = 's'
                      AND p.proowner = ?::pg_catalog.oid
                      AND l.lanname = 'sql'
                      AND pg_catalog.format_type(p.prorettype, NULL) = 'text'
                      AND p.prosqlbody IS NULL
                      AND p.proconfig = ARRAY[?::pg_catalog.text]
                      AND pg_catalog.encode(
                          pg_catalog.sha256(
                              pg_catalog.convert_to(
                                  pg_catalog.btrim(pg_catalog.regexp_replace(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), '[[:space:]]+', ' ', 'g')),
                                  'UTF8'
                              )
                          ),
                          'hex'
                      ) = ?
                )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, logicalNsOid)
            stmt.setLong(2, coreOwnerOid)
            stmt.setString(3, CanonicalPatchMismatchProsrcSha256)
            stmt.setLong(4, logicalNsOid)
            stmt.setLong(5, coreOwnerOid)
            stmt.setString(6, expectedHistorySearchPath)
            stmt.setString(7, CanonicalHistoryPositionProsrcSha256)
            stmt.setLong(8, logicalNsOid)
            stmt.setLong(9, coreOwnerOid)
            stmt.setString(10, expectedHistorySearchPath)
            stmt.setString(11, CanonicalHistoryFrontierProsrcSha256)
            stmt.executeQuery().use { rs ->
                check(rs.next() && rs.getBoolean(1)) {
                    "Transition L0/L1 R8 functions in '$logicalSchema' (for '$physicalSchema') failed signature, owner, search_path, or canonical prosrc SHA-256 verification."
                }
            }
        }
    }
    verifyLogicalSchemaFunctions(appNsOid, appSchema, appSqlIdent)
    verifyLogicalSchemaFunctions(roNsOid, roSchema, roSqlIdent)
}

private fun verifyTransitionAclsPublicGrantableAndClosure(
    connection: Connection,
    physicalSchema: String,
    namespaceOid: Long,
    appNsOid: Long,
    roNsOid: Long,
    writerRoleName: String,
    customReadOnlyRole: String?,
    r8RoOwnerOid: Long,
) {
    val strictRoClosure = customReadOnlyRole != null
    connection.prepareStatement(
        """
        WITH privs AS (
            SELECT 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                   CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END AS all_tbl
        ),
        w AS (
            SELECT r.oid AS w_oid, r.rolsuper AS w_super
            FROM pg_catalog.pg_roles r
            WHERE r.rolname = ?
        )
        SELECT
            -- Zero PUBLIC privileges on R8 schemas, R8 views/functions, physical history/preview, and staging tables.
            NOT pg_catalog.has_schema_privilege('public', ?::pg_catalog.oid, 'USAGE,CREATE')
            AND NOT pg_catalog.has_schema_privilege('public', ?::pg_catalog.oid, 'USAGE,CREATE')
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c, privs
                WHERE c.relnamespace IN (?::pg_catalog.oid, ?::pg_catalog.oid)
                  AND pg_catalog.has_table_privilege('public', c.oid, privs.all_tbl)
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_proc p
                WHERE p.pronamespace IN (?::pg_catalog.oid, ?::pg_catalog.oid)
                  AND pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE')
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c, privs
                WHERE c.relnamespace = ?::pg_catalog.oid
                  AND c.relname IN ('agent_commits', 'agent_timeline_preview_view', 'kodex_v24_commit_patch', 'kodex_v24_progress')
                  AND (pg_catalog.has_table_privilege('public', c.oid, privs.all_tbl)
                       OR pg_catalog.has_any_column_privilege('public', c.oid, 'SELECT,INSERT,UPDATE,REFERENCES'))
            )
            -- Zero is_grantable and zero PUBLIC / unauthorized non-PUBLIC grantees on <app> schema, views, functions.
            AND NOT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_namespace n
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(n.nspacl, pg_catalog.acldefault('n', n.nspowner))) AS a
                CROSS JOIN w
                WHERE n.oid = ?::pg_catalog.oid
                  AND (
                      a.is_grantable
                      OR a.grantee = 0::pg_catalog.oid
                      OR (
                          NOT pg_catalog.pg_has_role(a.grantee, n.nspowner, 'USAGE')
                          AND NOT (
                              a.privilege_type = 'USAGE'
                              AND (a.grantee = w.w_oid OR (NOT w.w_super AND pg_catalog.pg_has_role(w.w_oid, a.grantee, 'USAGE')))
                          )
                      )
                  )
            )
            AND NOT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_class c
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(c.relacl, pg_catalog.acldefault('r', c.relowner))) AS a
                CROSS JOIN w
                WHERE c.relnamespace = ?::pg_catalog.oid
                  AND (
                      a.is_grantable
                      OR a.grantee = 0::pg_catalog.oid
                      OR (
                          NOT pg_catalog.pg_has_role(a.grantee, c.relowner, 'USAGE')
                          AND NOT (
                              a.privilege_type = 'SELECT'
                              AND (a.grantee = w.w_oid OR (NOT w.w_super AND pg_catalog.pg_has_role(w.w_oid, a.grantee, 'USAGE')))
                          )
                      )
                  )
            )
            AND NOT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_proc p
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(p.proacl, pg_catalog.acldefault('f', p.proowner))) AS a
                CROSS JOIN w
                WHERE p.pronamespace = ?::pg_catalog.oid
                  AND (
                      a.is_grantable
                      OR a.grantee = 0::pg_catalog.oid
                      OR (
                          NOT pg_catalog.pg_has_role(a.grantee, p.proowner, 'USAGE')
                          AND NOT (
                              a.privilege_type = 'EXECUTE'
                              AND (a.grantee = w.w_oid OR (NOT w.w_super AND pg_catalog.pg_has_role(w.w_oid, a.grantee, 'USAGE')))
                          )
                      )
                  )
            )
            -- Zero is_grantable and closed non-PUBLIC grantees on <ro> schema, views, functions.
            AND NOT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_namespace n
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(n.nspacl, pg_catalog.acldefault('n', n.nspowner))) AS a
                LEFT JOIN pg_catalog.pg_roles gr ON gr.oid = a.grantee
                WHERE n.oid = ?::pg_catalog.oid
                  AND (
                      a.is_grantable
                      OR a.grantee = 0::pg_catalog.oid
                      OR (
                          NOT pg_catalog.pg_has_role(a.grantee, n.nspowner, 'USAGE')
                          AND NOT (
                              a.privilege_type = 'USAGE'
                              AND (
                                  a.grantee = ?::pg_catalog.oid
                                  OR gr.rolname = ?
                                  OR (?::pg_catalog.text IS NOT NULL AND gr.rolname = ?)
                                  OR (NOT ? AND gr.oid IS NOT NULL AND NOT (gr.rolsuper OR gr.rolcreaterole OR gr.rolcreatedb OR gr.rolreplication OR gr.rolbypassrls))
                              )
                          )
                      )
                  )
            )
            AND NOT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_class c
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(c.relacl, pg_catalog.acldefault('r', c.relowner))) AS a
                LEFT JOIN pg_catalog.pg_roles gr ON gr.oid = a.grantee
                WHERE c.relnamespace = ?::pg_catalog.oid
                  AND (
                      a.is_grantable
                      OR a.grantee = 0::pg_catalog.oid
                      OR (
                          a.grantee <> c.relowner
                          AND NOT (
                              a.privilege_type = 'SELECT'
                              AND (
                                  gr.rolname = ?
                                  OR (?::pg_catalog.text IS NOT NULL AND gr.rolname = ?)
                                  OR (NOT ? AND gr.oid IS NOT NULL AND NOT (gr.rolsuper OR gr.rolcreaterole OR gr.rolcreatedb OR gr.rolreplication OR gr.rolbypassrls))
                              )
                          )
                      )
                  )
            )
            AND NOT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_proc p
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(p.proacl, pg_catalog.acldefault('f', p.proowner))) AS a
                LEFT JOIN pg_catalog.pg_roles gr ON gr.oid = a.grantee
                WHERE p.pronamespace = ?::pg_catalog.oid
                  AND (
                      a.is_grantable
                      OR a.grantee = 0::pg_catalog.oid
                      OR (
                          NOT pg_catalog.pg_has_role(a.grantee, p.proowner, 'USAGE')
                          AND NOT (
                              a.privilege_type = 'EXECUTE'
                              AND (
                                  (p.proname = 'kodex_v24_patch_mismatch' AND a.grantee = ?::pg_catalog.oid)
                                  OR gr.rolname = ?
                                  OR (?::pg_catalog.text IS NOT NULL AND gr.rolname = ?)
                                  OR (NOT ? AND gr.oid IS NOT NULL AND NOT (gr.rolsuper OR gr.rolcreaterole OR gr.rolcreatedb OR gr.rolreplication OR gr.rolbypassrls))
                              )
                          )
                      )
                  )
            )
            -- Closed non-PUBLIC / non-grantable ACLs on kodex_v24_commit_patch (owner, r8RoOwner SELECT, writer SELECT only)
            -- and kodex_v24_progress (owner only).
            AND NOT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_class c
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(c.relacl, pg_catalog.acldefault('r', c.relowner))) AS a
                CROSS JOIN w
                WHERE c.relnamespace = ?::pg_catalog.oid
                  AND c.relname = 'kodex_v24_commit_patch'
                  AND (
                      a.is_grantable
                      OR a.grantee = 0::pg_catalog.oid
                      OR (
                          NOT pg_catalog.pg_has_role(a.grantee, c.relowner, 'USAGE')
                          AND NOT (
                              a.privilege_type = 'SELECT'
                              AND (
                                  a.grantee = ?::pg_catalog.oid
                                  OR a.grantee = w.w_oid
                                  OR (NOT w.w_super AND pg_catalog.pg_has_role(w.w_oid, a.grantee, 'USAGE'))
                              )
                          )
                      )
                  )
            )
            AND NOT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_class c
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(c.relacl, pg_catalog.acldefault('r', c.relowner))) AS a
                WHERE c.relnamespace = ?::pg_catalog.oid
                  AND c.relname = 'kodex_v24_progress'
                  AND (
                      a.is_grantable
                      OR a.grantee = 0::pg_catalog.oid
                      OR NOT pg_catalog.pg_has_role(a.grantee, c.relowner, 'USAGE')
                  )
            )
            AND NOT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_attribute att
                JOIN pg_catalog.pg_class c ON c.oid = att.attrelid
                WHERE c.relnamespace IN (?::pg_catalog.oid, ?::pg_catalog.oid, ?::pg_catalog.oid)
                  AND (
                      c.relnamespace IN (?::pg_catalog.oid, ?::pg_catalog.oid)
                      OR c.relname IN ('kodex_v24_commit_patch', 'kodex_v24_progress')
                  )
                  AND att.attacl IS NOT NULL
            )
        """.trimIndent(),
    ).use { stmt ->
        var idx = 1
        stmt.setString(idx++, writerRoleName)
        stmt.setLong(idx++, appNsOid)
        stmt.setLong(idx++, roNsOid)
        stmt.setLong(idx++, appNsOid)
        stmt.setLong(idx++, roNsOid)
        stmt.setLong(idx++, appNsOid)
        stmt.setLong(idx++, roNsOid)
        stmt.setLong(idx++, namespaceOid)
        stmt.setLong(idx++, appNsOid)
        stmt.setLong(idx++, appNsOid)
        stmt.setLong(idx++, appNsOid)
        stmt.setLong(idx++, roNsOid)
        stmt.setLong(idx++, r8RoOwnerOid)
        stmt.setString(idx++, DefaultReadOnlyRoleName)
        stmt.setString(idx++, customReadOnlyRole)
        stmt.setString(idx++, customReadOnlyRole)
        stmt.setBoolean(idx++, strictRoClosure)
        stmt.setLong(idx++, roNsOid)
        stmt.setString(idx++, DefaultReadOnlyRoleName)
        stmt.setString(idx++, customReadOnlyRole)
        stmt.setString(idx++, customReadOnlyRole)
        stmt.setBoolean(idx++, strictRoClosure)
        stmt.setLong(idx++, roNsOid)
        stmt.setLong(idx++, r8RoOwnerOid)
        stmt.setString(idx++, DefaultReadOnlyRoleName)
        stmt.setString(idx++, customReadOnlyRole)
        stmt.setString(idx++, customReadOnlyRole)
        stmt.setBoolean(idx++, strictRoClosure)
        stmt.setLong(idx++, namespaceOid)
        stmt.setLong(idx++, r8RoOwnerOid)
        stmt.setLong(idx++, namespaceOid)
        stmt.setLong(idx++, namespaceOid)
        stmt.setLong(idx++, appNsOid)
        stmt.setLong(idx++, roNsOid)
        stmt.setLong(idx++, appNsOid)
        stmt.setLong(idx++, roNsOid)
        stmt.executeQuery().use { rs ->
            check(rs.next() && rs.getBoolean(1)) {
                "Transition L0/L1 R8 or staging objects in '$physicalSchema' failed PUBLIC, is_grantable, or non-PUBLIC grantee closure checks."
            }
        }
    }
}

/**
 * Verifies a read-only SQL role against an active `L0`/`L1` transition schema (`verifyReadOnlySqlRole`
 * entry point): confirms genuine `L0`/`L1` first, then enforces exact R8 `<schema>_v24_ro` +
 * `<physical>` 5-relation ACLs, revoked physical history bypass, and minimal dedicated RO view owner.
 */
internal fun verifyReadOnlySqlRoleInTransitionL(
    connection: Connection,
    catalog: PostgresSchemaCatalog,
    acl: SchemaAclProjection,
    expectedDatabase: String,
    spec: KodexPersistenceVersionSpec,
    roleName: String,
) {
    verifyTransitionLSchema(
        connection = connection,
        catalog = catalog,
        acl = acl,
        expectedDatabase = expectedDatabase,
        spec = spec,
        writerRoleName = acl.currentUserName,
        customReadOnlyRole = roleName,
    )
}

private fun verifySingleReadOnlyRoleInTransitionL(
    connection: Connection,
    physicalSchema: String,
    namespaceOid: Long,
    appNsOid: Long,
    roNsOid: Long,
    roleName: String,
) {
    val allowedPhysArray = connection.createArrayOf("text", TransitionExpectedReadOnlyPhysicalRelations.toTypedArray())
    val allowedRoArray = connection.createArrayOf("text", TransitionExpectedReadOnlyLogicalViews.toTypedArray())
    try {
        connection.prepareStatement(
            """
            SELECT
                NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
                AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members m WHERE m.member = r.oid)
                AND pg_catalog.has_schema_privilege(r.oid, ?::pg_catalog.oid, 'USAGE')
                AND NOT pg_catalog.has_schema_privilege(r.oid, ?::pg_catalog.oid, 'CREATE')
                AND pg_catalog.has_schema_privilege(r.oid, ?::pg_catalog.oid, 'USAGE')
                AND NOT pg_catalog.has_schema_privilege(r.oid, ?::pg_catalog.oid, 'CREATE')
                AND NOT pg_catalog.has_schema_privilege(r.oid, ?::pg_catalog.oid, 'USAGE,CREATE')
                AND (
                    SELECT pg_catalog.count(*) = 3
                       AND pg_catalog.bool_and(
                           pg_catalog.has_table_privilege(r.oid, c.oid, 'SELECT')
                           AND NOT pg_catalog.has_table_privilege(r.oid, c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' || CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
                           AND NOT pg_catalog.has_any_column_privilege(r.oid, c.oid, 'INSERT,UPDATE,REFERENCES')
                       )
                    FROM pg_catalog.pg_class c
                    WHERE c.relnamespace = ?::pg_catalog.oid
                      AND c.relname = ANY (?::text[])
                )
                AND (
                    SELECT pg_catalog.count(*) = 2
                       AND pg_catalog.bool_and(
                           pg_catalog.has_table_privilege(r.oid, c.oid, 'SELECT')
                           AND NOT pg_catalog.has_table_privilege(r.oid, c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' || CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
                           AND NOT pg_catalog.has_any_column_privilege(r.oid, c.oid, 'INSERT,UPDATE,REFERENCES')
                       )
                    FROM pg_catalog.pg_class c
                    WHERE c.relnamespace = ?::pg_catalog.oid
                      AND c.relname = ANY (?::text[])
                )
                AND NOT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_class c
                    WHERE c.relnamespace = ?::pg_catalog.oid
                      AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
                      AND NOT (c.relname = ANY (?::text[]))
                      AND CASE
                          WHEN c.relkind IN ('r', 'p', 'v', 'm', 'f') THEN
                              pg_catalog.has_table_privilege(r.oid, c.oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' || CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
                              OR pg_catalog.has_any_column_privilege(r.oid, c.oid, 'SELECT,INSERT,UPDATE,REFERENCES')
                          ELSE FALSE
                      END
                )
                AND NOT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_class c
                    WHERE c.relnamespace = ?::pg_catalog.oid
                      AND c.relkind = 'S'
                      AND CASE
                          WHEN c.relkind = 'S' THEN pg_catalog.has_sequence_privilege(r.oid, c.oid, 'USAGE,SELECT,UPDATE')
                          ELSE FALSE
                      END
                )
                AND (
                    SELECT pg_catalog.count(*) = 3
                       AND pg_catalog.bool_and(pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE'))
                    FROM pg_catalog.pg_proc p
                    WHERE p.pronamespace = ?::pg_catalog.oid
                      AND (
                          (p.proname = 'agent_sql_owner_ids' AND pg_catalog.oidvectortypes(p.proargtypes) = '')
                          OR (p.proname = 'agent_sql_owner_token' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text')
                          OR (p.proname = 'is_public_agent_commit' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text, jsonb')
                      )
                )
                AND (
                    SELECT pg_catalog.count(*) = 3
                       AND pg_catalog.bool_and(pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE'))
                    FROM pg_catalog.pg_proc p
                    WHERE p.pronamespace = ?::pg_catalog.oid
                      AND (
                          (p.proname = 'kodex_v24_patch_mismatch' AND pg_catalog.oidvectortypes(p.proargtypes) = '')
                          OR (p.proname = 'agent_history_position' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint')
                          OR (p.proname = 'agent_history_frontier' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint')
                      )
                )
                AND NOT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_proc p
                    WHERE p.pronamespace = ?::pg_catalog.oid
                      AND NOT (
                          (p.proname = 'agent_sql_owner_ids' AND pg_catalog.oidvectortypes(p.proargtypes) = '')
                          OR (p.proname = 'agent_sql_owner_token' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text')
                          OR (p.proname = 'is_public_agent_commit' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text, jsonb')
                      )
                      AND pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE')
                )
            FROM pg_catalog.pg_roles r
            WHERE r.rolname = ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, namespaceOid)
            stmt.setLong(2, namespaceOid)
            stmt.setLong(3, roNsOid)
            stmt.setLong(4, roNsOid)
            stmt.setLong(5, appNsOid)
            stmt.setLong(6, namespaceOid)
            stmt.setArray(7, allowedPhysArray)
            stmt.setLong(8, roNsOid)
            stmt.setArray(9, allowedRoArray)
            stmt.setLong(10, namespaceOid)
            stmt.setArray(11, allowedPhysArray)
            stmt.setLong(12, namespaceOid)
            stmt.setLong(13, namespaceOid)
            stmt.setLong(14, roNsOid)
            stmt.setLong(15, namespaceOid)
            stmt.setString(16, roleName)
            stmt.executeQuery().use { rs ->
                check(rs.next() && rs.getBoolean(1)) {
                    "Read-only SQL role '$roleName' failed strict L0/L1 R8 privilege verification on schema '$physicalSchema'."
                }
            }
        }
    } finally {
        runCatching { allowedPhysArray.free() }
        runCatching { allowedRoArray.free() }
    }
}

/**
 * Strict read-only `L0`/`L1` transition verifier for `preflightSharedSettings` in `TargetSchema`
 * mode on the `legacy33 -> 0.24.0` edge (§2 L16, §5 L41). Runs inside the caller's already-locked
 * `REPEATABLE READ, READ ONLY` transaction without switching `search_path`.
 */
internal fun verifyTransitionLForSettingsPreflight(
    connection: Connection,
    physicalSchema: String,
    expectedDatabase: String,
    spec: KodexPersistenceVersionSpec,
    writerRoleName: String?,
    customReadOnlyRole: String?,
): KodexRuntimeSchemaPhase {
    val probe = PostgresSchemaCatalog(connection, physicalSchema)
    val catalog = probe.rereadAfterLockOrInstall(connection)
    val requestedRoles = buildSet {
        writerRoleName?.let(::add)
        customReadOnlyRole?.let(::add)
    }
    val acl = catalog.rereadAclProjection(
        connection = connection,
        requestedRoles = requestedRoles,
        includeDefaultReaderIfPresent = true,
    )
    return verifyTransitionLSchema(
        connection = connection,
        catalog = catalog,
        acl = acl,
        expectedDatabase = expectedDatabase,
        spec = spec,
        writerRoleName = writerRoleName ?: acl.currentUserName,
        customReadOnlyRole = customReadOnlyRole,
    )
}
