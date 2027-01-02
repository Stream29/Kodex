package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.agentstorage.postgres.CorePrivateTables
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import io.github.stream29.kodex.agentstorage.postgres.logicalAppSchemaName
import io.github.stream29.kodex.agentstorage.postgres.logicalReadOnlySchemaName
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.scheduler.postgres.scheduledJobsDdl
import java.sql.Connection
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private data class TrustedSchemaTarget(
    val databaseOid: Long,
    val databaseName: String,
    val namespaceOid: Long,
    val schemaName: String,
    val schemaVersionOid: Long?,
)

private val CloudPrivateTables: Set<String> = setOf(
    "tenants",
    "cloud_admin_audit_logs",
    "cloud_system_policy",
    "users",
    "email_challenges",
    "email_send_limits",
    "tenant_invitations",
    "tenant_shared_settings",
    "user_shared_settings",
    "user_notification_hooks",
    "cloud_mcp_servers",
    "cloud_backend_metadata",
    "cloud_environments",
    "cloud_environment_shells",
    "cloud_device_tokens",
    "cloud_browser_sessions",
    "user_web_push_subscriptions",
    "cloud_webauthn_credentials",
    "cloud_providers",
    "cloud_oauth_attempts",
    "cloud_device_auth",
    "cloud_passkey_challenges",
)

private val ProjectionPrivateTables: Set<String> = setOf(
    "projection_lane",
    "projection_change",
)

internal val ManagedPrivateTables: Set<String> =
    CorePrivateTables + CloudPrivateTables + ProjectionPrivateTables

private val PublicReadOnlyRelations: Set<String> = SchemaReaderPrivileges.PublicReadOnlyRelations

private val RetiredTables: Set<String> = setOf(
    "agent_control_settlements",
    "agent_await_deadlines",
    "cloud_openai_credentials",
    "dynamic_events",
    "event_awaits",
    "event_interests",
    "cloud_admin_user",
    "cloud_settings",
    "cloud_web_push_subscriptions",
) + SchemaCodeContract.RETIRED_PROJECTION_RELATIONS

internal val AllRetiredRelations: Set<String> = RetiredTables + RetiredLegacyAcpRelations

private val CoreRelations: Set<String> = ManagedPrivateTables + setOf("schema_version") + PublicReadOnlyRelations

private val LegacyAndSpecialRelationNames: Set<String> = setOf(
    "sessions",
    "session_id_seq",
    "sessions_session_id_seq",
    "media_storage_site",
    "media_migration_batches",
    "media_mig_origin_backup",
)

private val HistoricalRetiredIndexNames: Set<String> = setOf(
    "idx_agents_tenant",
    "idx_agents_roots_active_frontier",
    "idx_agents_roots_completion",
    "idx_agents_unclosed_turn",
    "idx_agents_turn_open",
    "idx_agents_owner_unarchived_updated",
    "idx_agents_roots_owner_env_cwd",
    "idx_subagent_waiting",
    "idx_subagent_history",
    "idx_schedules_session_id",
    "idx_schedules_trigger_at",
    "idx_sessions_acp_client_cwd_updated",
    "idx_sessions_archived_updated",
    "idx_sessions_builtin_env_cwd_updated",
    "idx_sessions_client_config",
    "idx_sessions_env_cwd_unarchived_updated",
    "idx_sessions_env_cwd_updated",
    "idx_sessions_unarchived_updated",
    "idx_dynamic_events_gc",
    "idx_event_awaits_ask_creator_pending",
    "idx_event_awaits_attached_until",
    "idx_event_awaits_managed_agent_unconsumed",
    "idx_event_awaits_managed_pending",
    "idx_event_awaits_managed_resolved_unconsumed",
    "idx_event_awaits_retain_until",
    "idx_event_interests_owner",
    "idx_event_interests_wait_event",
    "idx_terminal_preparing",
    "idx_wakeup_event",
    "idx_pg_wakeup_outbox_deliver_after",
    "tenants_deleting_at_idx",
    "users_active_tenant_user_idx",
    "users_single_active_owner_idx",
    "idx_email_challenges_expires_at",
    "idx_email_send_limits_window_start",
)

private val HistoricalRetiredFunctionNames: Set<String> = setOf(
    "migrate_agent_settings",
    "kodex_v7_escape_nul",
    "kodex_v7_unescape_nul",
    "kodex_v8_escape_nul",
    "kodex_v9_frontier_kind",
    "kodex_v9_has_pending_ask",
    "kodex_v9_is_completion_clear_pending",
    "kodex_v10_ceil_pg_micros",
    "kodex_v10_decode_v8_terminal_seq",
    "kodex_v10_escape_nul",
    "kodex_v10_normalize_pg_micros",
    "kodex_v10_unescape_nul",
    "kodex_v10_validate_zone",
    "kodex_v19_clean_plan_args",
    "kodex_v19_has_residue",
    "kodex_v19_transform_commit",
    "kodex_v19_transform_legacy_plan_update",
    "kodex_v19_transform_pending_item",
    "kodex_v19_transform_plan_update",
    "kodex_v19_transform_progress_note",
    "kodex_v19_transform_retained_item",
    "kodex_v20_parse_turn_list",
    "kodex_v33_pair_hash_row",
)

private val VacuumCheckedRelations: Set<String> =
    CoreRelations +
        AllRetiredRelations +
        managedSequenceContracts.map(SequenceContract::name) +
        LegacyAndSpecialRelationNames

private val VacuumCheckedIndexes: Set<String> = buildSet {
    for (table in managedTableContracts) {
        for (index in table.indexes) {
            val named = index.binding as? IndexBinding.ByName
            if (named != null) add(named.name)
        }
        addAll(table.retiredIndexes)
    }
    addAll(HistoricalRetiredIndexNames)
}

private val VacuumCheckedFunctions: Set<String> = buildSet {
    SchemaCodeContract.REQUIRED_FUNCTIONS.mapTo(this) { it.name }
    addAll(SchemaCodeContract.RETIRED_FUNCTION_NAMES)
    addAll(HistoricalRetiredFunctionNames)
}

private val VacuumCheckedTypes: Set<String> = VacuumCheckedRelations

private fun qualifyScheduledJobsDdl(schemaIdent: String): List<String> =
    scheduledJobsDdl.map { statement ->
        statement
            .replace("CREATE SEQUENCE scheduler_ticket_seq", "CREATE SEQUENCE $schemaIdent.scheduler_ticket_seq")
            .replace("CREATE TABLE scheduled_jobs", "CREATE TABLE $schemaIdent.scheduled_jobs")
            .replace("ON scheduled_jobs ", "ON $schemaIdent.scheduled_jobs ")
    }

/**
 * Composes DBXYZ/PG53/R5 final-state fresh-schema DDL in acyclic module-owned dependency order:
 * 1. Three-part `schema_version` table + single `(D, false)` row ([schemaVersionFreshDdl]) +
 *    trusted target-first `search_path` + backend identity (`/kodex-fresh-identity.sql`:
 *    `tenants`, `users`, fixed-identity triggers, two pure `IMMUTABLE` payload validators);
 * 2. Core tables (`/kodex-fresh-core-tables.sql`, owned by `:agent-core-storage-postgres`);
 * 3. Scheduler final-state DDL (`scheduledJobsDdl`, owned by `:scheduler-postgres`);
 * 4. Cloud tables (`/kodex-fresh-cloud-tables.sql`, owned by `:backend-persistence`);
 * 5. Core functions, views, RLS, and core triggers including `agents_require_owner`
 *    (`/kodex-fresh-core-code.sql`, owned by `:agent-core-storage-postgres`);
 * 6. Cloud functions, RLS policies, and remaining cross-table triggers
 *    (`/kodex-fresh-cloud-code.sql`, owned by `:backend-persistence`);
 * 7. Bounded projection journal tables (`projection_lane`, `projection_change`) and
 *    `SECURITY DEFINER` initialization triggers (`tenants_init_projection_lane`,
 *    `users_init_projection_lanes`) (`/kodex-fresh-projection.sql`, owned by `:backend-persistence`);
 * 8. `PUBLIC` privilege revocations across all managed tables, views, and sequences.
 */
internal fun coreDdlForSchema(
    schema: String,
    targetVersion: KodexSchemaVersion = KodexPersistenceVersionSpec.current().schemaVersion,
    loader: FreshSchemaDdlLoader = DefaultFreshSchemaDdlLoader,
): List<String> {
    val s = quotePostgresIdentifier(schema)
    val privateTableList = (ManagedPrivateTables + "schema_version")
        .joinToString { "$s.${quotePostgresIdentifier(it)}" }
    val publicReadOnlyTableList = PublicReadOnlyRelations
        .joinToString { "$s.${quotePostgresIdentifier(it)}" }
    return buildList {
        addAll(schemaVersionFreshDdl(schema, targetVersion))
        add("SET LOCAL search_path TO $s, pg_catalog, pg_temp")
        add(loader.identitySql())
        add(loader.coreTablesSql())
        addAll(qualifyScheduledJobsDdl(s))
        add(loader.cloudTablesSql())
        add(loader.coreCodeSql())
        add(loader.cloudCodeSql())
        add(loader.projectionSql())
        add("REVOKE ALL PRIVILEGES ON TABLE $privateTableList FROM PUBLIC")
        add("REVOKE ALL PRIVILEGES ON TABLE $publicReadOnlyTableList FROM PUBLIC")
        add("REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA $s FROM PUBLIC")
    }
}

/** Lock wait timeout (< statement budget < socket timeout < Job 600s deadline) for migrate only. */
public const val MigrateLockTimeoutSeconds: Int = 30

/** Total SQL statement budget (< socket timeout < Job 600s deadline) for migrate only. */
public const val MigrateStatementBudgetSeconds: Int = 420

/** Socket read timeout applied only to the dedicated migrate connection. */
public const val MigrateSocketTimeoutSeconds: Int = 480

/**
 * Verifies an existing PostgreSQL schema against this artifact's sparse required schema version
 * `D` (`maintenance = false`) in strict [SchemaValidationMode.EXACT] mode without writing
 * (rejects empty schemas and all unmatched objects including `INVALID` indexes).
 */
public fun verifyKodexPostgresSchema(
    database: PostgresDatabase,
    appRole: String? = null,
    readOnlyRole: String? = null,
) {
    migrateKodexPostgresSchema(
        database = database,
        appRole = appRole,
        readOnlyRole = readOnlyRole,
        verifyOnly = true,
    )
}

/**
 * Initializes a truly empty PostgreSQL schema directly to the artifact's sparse required schema
 * version `D` (`maintenance = false`) using module-owned final-state fresh DDL, or verifies an
 * existing `D` schema idempotently in strict [SchemaValidationMode.EXACT] mode (verify-only, zero
 * writes; rejects all unmatched objects including `INVALID` indexes) under DBXYZ R4 §3 and RMF38.
 *
 * Both paths verify a trusted namespace first, run bounded `READ COMMITTED`, acquire the
 * `kodex.schema.init` transaction advisory lock before locking `schema_version`, and re-read
 * catalog state after locking. When [verifyOnly] is `true`, fresh initialization is strictly
 * disabled even on a truly empty schema. Refuses automatic upgrades of `legacy33` or any older,
 * newer, maintenance-mode, or structurally drifted schema.
 */
public fun migrateKodexPostgresSchema(
    database: PostgresDatabase,
    appRole: String? = null,
    readOnlyRole: String? = null,
    verifyOnly: Boolean = false,
) {
    val (resolvedAppRole, resolvedRoRole, requestedRoles) = validateMigrateRoles(appRole, readOnlyRole)
    val versionSpec = KodexPersistenceVersionSpec.current()

    val budgetDeadline = TimeSource.Monotonic.markNow() + MigrateStatementBudgetSeconds.seconds
    database.physicalTransaction(isolation = PostgresTransactionIsolation.ReadCommitted) {
        val jdbc = connection.connection as Connection
        jdbc.createStatement().use { stmt ->
            stmt.execute("SET LOCAL lock_timeout = '${MigrateLockTimeoutSeconds}s'")
        }
        applyRemainingBudget(jdbc, budgetDeadline)

        var catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
        check(jdbc.isTrustedSchemaNamespace(catalog.namespaceOid, catalog.schema)) {
            "PostgreSQL schema '${catalog.schema}' (oid=${catalog.namespaceOid}) is not a trusted namespace."
        }

        // Acquire the fixed domain advisory lock on both migrate paths before checking vacuum state
        // or locking schema_version, then re-read strictly bound to (namespaceOid, schema).
        acquireSchemaInitAdvisoryLock(jdbc, catalog.namespaceOid)
        applyRemainingBudget(jdbc, budgetDeadline)
        check(jdbc.isTrustedSchemaNamespace(catalog.namespaceOid, catalog.schema)) {
            "PostgreSQL schema '${catalog.schema}' (oid=${catalog.namespaceOid}) failed post-lock trust verification."
        }
        catalog = PostgresSchemaCatalog.fromRelations(catalog.rereadRelations(jdbc))
        catalog.rejectLegacySessions()

        val vacuumConflicts = findManagedVacuumConflicts(jdbc, catalog)
        if (vacuumConflicts.isEmpty()) {
            check(!verifyOnly) {
                "Cannot verify empty PostgreSQL schema '${catalog.schema}' under --verify-only: " +
                    "schema_version is missing and --verify-only never initializes a fresh schema " +
                    "(expected=${versionSpec.schemaVersion.canonical}, app=${versionSpec.applicationVersion.canonical})."
            }
            // Fresh initialization composes module-owned final-state DDL (including bounded
            // projection journal tables and initialization triggers) + (D, false) without legacy
            // GUC role grants; the unified ACL matrix below applies all fresh revokes and grants.
            val ddl = coreDdlForSchema(catalog.schema, targetVersion = versionSpec.schemaVersion)
            catalog.withTrustedSearchPath(jdbc) {
                jdbc.createStatement().use { stmt -> ddl.forEach { stmt.execute(it) } }
            }
            applyRemainingBudget(jdbc, budgetDeadline)

            // Rebuild the full structural projection after all DDL installation.
            catalog = catalog.rereadAfterLockOrInstall(jdbc)
            val preGrantAcl = catalog.rereadAclProjection(
                connection = jdbc,
                requestedRoles = requestedRoles,
                includeDefaultReaderIfPresent = true,
            )
            // Apply unified fresh-schema revokes and grants under pg_catalog, pg_temp and immediately
            // re-read BOTH structural and ACL projections before Exact verification (kanban L15, L43).
            val applyResult = SchemaAclFreshInitializer.applyFreshBootstrapAndReread(
                connection = jdbc,
                projection = preGrantAcl,
                appRole = resolvedAppRole,
                readOnlyRole = resolvedRoRole,
            )
            applyRemainingBudget(jdbc, budgetDeadline)

            val postGrantCatalog = catalog.rereadAfterLockOrInstall(jdbc)
            val freshWriterRole = resolvedAppRole ?: applyResult.updatedProjection.currentUserName
            requireRuntimeSchemaVersionWithCatalog(
                connection = jdbc,
                projection = postGrantCatalog.requireProjection(),
                expectedDatabase = database.config.database,
                spec = versionSpec,
                aclProjection = applyResult.updatedProjection,
                verifyAcl = true,
                writerRoleName = freshWriterRole,
                customReadOnlyRole = resolvedRoRole,
            )
            verifySchemaVersionPrivileges(applyResult.updatedProjection, resolvedAppRole, resolvedRoRole)
            requireCoreSchemaBody(
                connection = jdbc,
                catalog = postGrantCatalog,
                mode = SchemaValidationMode.EXACT,
                aclProjection = applyResult.updatedProjection,
                customReadOnlyRole = resolvedRoRole,
            )
            verifyNoTransitionLeftoversInFinalSchema(jdbc, postGrantCatalog.schema, postGrantCatalog.namespaceOid)
            verifyMigrationPrivileges(applyResult.updatedProjection, resolvedAppRole, resolvedRoRole)
            database.pinExpectedSchemaVersion(
                versionSpec.schemaVersion.major,
                versionSpec.schemaVersion.minor,
                versionSpec.schemaVersion.patch,
            )
            return@physicalTransaction
        }

        val versionRelation = catalog.relation("schema_version")
        check(versionRelation != null) {
            "Cannot migrate or verify PostgreSQL schema '${catalog.schema}': schema_version is missing, " +
                "but conflicting Kodex objects exist ($vacuumConflicts; " +
                "expected=${versionSpec.schemaVersion.canonical}, app=${versionSpec.applicationVersion.canonical})."
        }
        check(versionRelation.kind == "r" && versionRelation.persistence == "p") {
            "Cannot lock '${catalog.schema}.schema_version': expected an ordinary permanent table " +
                "(found kind='${versionRelation.kind}', persistence='${versionRelation.persistence}')."
        }
        val s = quotePostgresIdentifier(catalog.schema)
        jdbc.createStatement().use { stmt -> stmt.execute("LOCK TABLE $s.schema_version IN ACCESS EXCLUSIVE MODE") }
        applyRemainingBudget(jdbc, budgetDeadline)

        // Verify-only re-entry: zero DDL, GRANT, REVOKE, or UPDATE.
        // Re-read structural and ACL snapshots strictly after acquiring the exclusive table lock.
        val postLockCatalog = catalog.rereadAfterLockOrInstall(jdbc)
        postLockCatalog.rejectLegacySessions()
        val postLockAcl = postLockCatalog.rereadAclProjection(
            connection = jdbc,
            requestedRoles = requestedRoles,
            includeDefaultReaderIfPresent = true,
        )
        val writerRole = resolvedAppRole ?: postLockAcl.currentUserName
        when (
            val versionOutcome = verifyOfflineMigrateTargetSchemaVersionWithCatalog(
                connection = jdbc,
                projection = postLockCatalog.requireProjection(),
                expectedDatabase = database.config.database,
                spec = versionSpec,
                aclProjection = postLockAcl,
                verifyAcl = true,
                writerRoleName = writerRole,
                customReadOnlyRole = resolvedRoRole,
            )
        ) {
            is SchemaVersionGateResult.Matched -> Unit
            is SchemaVersionGateResult.Rejected -> error(versionOutcome.formatMessage())
        }
        verifySchemaVersionPrivileges(postLockAcl, resolvedAppRole, resolvedRoRole)
        requireCoreSchemaBody(
            connection = jdbc,
            catalog = postLockCatalog,
            mode = SchemaValidationMode.EXACT,
            aclProjection = postLockAcl,
            customReadOnlyRole = resolvedRoRole,
        )
        verifyNoTransitionLeftoversInFinalSchema(jdbc, postLockCatalog.schema, postLockCatalog.namespaceOid)
        verifyMigrationPrivileges(postLockAcl, resolvedAppRole, resolvedRoRole)
        database.pinExpectedSchemaVersion(
            versionSpec.schemaVersion.major,
            versionSpec.schemaVersion.minor,
            versionSpec.schemaVersion.patch,
        )
    }
}

/**
 * Validates the existing PostgreSQL schema in strictly read-only mode after acquiring
 * `ACCESS SHARE` on `<physical>.schema_version`: accepts ONLY exact signed [KodexRuntimeSchemaPhase.L0],
 * [KodexRuntimeSchemaPhase.L1] (on the `legacy33 -> D` edge), or [KodexRuntimeSchemaPhase.F]
 * (`D`, `maintenance = false`, zero `0.24.0` transition leftovers, validated under
 * [SchemaValidationMode.RUNTIME_SUBSET] with extra-object ACL enforcement).
 *
 * Pre-resolves trusted database/schema identity in `READ COMMITTED READ ONLY`, then opens a fresh
 * `REPEATABLE READ READ ONLY` physical transaction locking `<physical>.schema_version IN ACCESS SHARE MODE`
 * before acquiring its first snapshot so identity, version/layout, structure, and raw+effective
 * privileges are verified inside one consistent post-lock snapshot. Never degrades on error and
 * never accepts pure `legacy33`, Expand `E`, `S0`, or drifted schemas.
 */
public fun requireKodexPostgresSchemaPhase(database: PostgresDatabase): KodexRuntimeSchemaPhase {
    val versionSpec = KodexPersistenceVersionSpec.current()
    val target = database.physicalTransaction(isolation = PostgresTransactionIsolation.ReadCommittedReadOnly) {
        val jdbc = connection.connection as Connection
        preResolveTrustedSchemaTarget(
            connection = jdbc,
            expectedDatabase = database.config.database,
            targetSchema = database.config.schema,
            requireSchemaVersion = true,
            versionSpec = versionSpec,
        )
    }
    val physIdent = quotePostgresIdentifier(target.schemaName)
    val phase = database.physicalTransaction(isolation = PostgresTransactionIsolation.RepeatableReadReadOnly) {
        val jdbc = connection.connection as Connection
        // Acquire ACCESS SHARE before any SELECT so the RR snapshot begins strictly post-lock.
        jdbc.createStatement().use { stmt ->
            stmt.execute("LOCK TABLE $physIdent.schema_version IN ACCESS SHARE MODE")
        }
        reverifyTrustedSchemaTargetAfterLock(jdbc, target, requireSchemaVersion = true)
        val catalog = PostgresSchemaCatalog.afterLockOrInstallForNamespace(
            connection = jdbc,
            namespaceOid = target.namespaceOid,
            schema = target.schemaName,
        )
        catalog.rejectLegacySessions()
        val acl = catalog.rereadAclProjection(
            connection = jdbc,
            requestedRoles = emptySet(),
            includeDefaultReaderIfPresent = true,
        )
        when (observeSchemaVersionColumnLayout(jdbc, catalog.namespaceOid)) {
            SchemaVersionColumnLayout.SemVerFiveColumn -> {
                requireRuntimeSchemaVersionWithCatalog(
                    connection = jdbc,
                    projection = catalog.requireProjection(),
                    expectedDatabase = database.config.database,
                    spec = versionSpec,
                    aclProjection = acl,
                    verifyAcl = true,
                    writerRoleName = acl.currentUserName,
                    customReadOnlyRole = null,
                )
                verifySchemaVersionPrivileges(acl, resolvedAppRole = null, resolvedRoRole = null)
                val acceptedExtras = requireCoreSchemaBody(
                    connection = jdbc,
                    catalog = catalog,
                    mode = SchemaValidationMode.RUNTIME_SUBSET,
                    aclProjection = acl,
                    customReadOnlyRole = null,
                )
                verifyNoV24TransitionLeftoversInRuntimeSubset(jdbc, catalog.schema, catalog.namespaceOid)
                verifyStartupPrivileges(acl, acceptedExtras)
                KodexRuntimeSchemaPhase.F
            }
            SchemaVersionColumnLayout.LegacyTwoColumn -> {
                verifyTransitionLSchema(
                    connection = jdbc,
                    catalog = catalog,
                    acl = acl,
                    expectedDatabase = database.config.database,
                    spec = versionSpec,
                    writerRoleName = acl.currentUserName,
                    customReadOnlyRole = null,
                )
            }
            SchemaVersionColumnLayout.Unknown -> error(
                "PostgreSQL schema '${catalog.schema}' has an unrecognized schema_version column layout.",
            )
        }
    }
    database.pinExpectedSchemaVersion(
        versionSpec.schemaVersion.major,
        versionSpec.schemaVersion.minor,
        versionSpec.schemaVersion.patch,
    )
    return phase
}

/**
 * Validates the existing PostgreSQL schema in strictly read-only mode, accepting exact post-lock
 * `L0`, `L1`, or `F` state (§2 L16, §5 L41).
 */
public fun requireKodexPostgresSchema(database: PostgresDatabase) {
    requireKodexPostgresSchemaPhase(database)
}

/**
 * Verifies effective (including inherited and `PUBLIC`) privileges for [roleName] in [database]'s
 * target schema strictly by namespace and relation OIDs without modifying PostgreSQL state.
 * Supports both post-lock `L0`/`L1` (R8 `<schema>_v24_ro` + revoked physical bypass) and `F`
 * (validated under [SchemaValidationMode.RUNTIME_SUBSET] with extra-object ACL boundaries inside a
 * single post-lock `REPEATABLE READ READ ONLY` snapshot).
 * Throws [IllegalStateException] if any privilege exceeds or falls short of the read-only SQL contract.
 */
public fun verifyReadOnlySqlRole(
    database: PostgresDatabase,
    roleName: String,
) {
    require(roleName.isNotBlank() && '\u0000' !in roleName) {
        "Read-only SQL role name must not be blank or contain NUL bytes."
    }
    val versionSpec = KodexPersistenceVersionSpec.current()
    val target = database.physicalTransaction(isolation = PostgresTransactionIsolation.ReadCommittedReadOnly) {
        val jdbc = connection.connection as Connection
        preResolveTrustedSchemaTarget(
            connection = jdbc,
            expectedDatabase = database.config.database,
            targetSchema = database.config.schema,
            requireSchemaVersion = true,
            versionSpec = versionSpec,
        )
    }
    val physIdent = quotePostgresIdentifier(target.schemaName)
    database.physicalTransaction(isolation = PostgresTransactionIsolation.RepeatableReadReadOnly) {
        val jdbc = connection.connection as Connection
        // Acquire ACCESS SHARE before any SELECT so the RR snapshot begins strictly post-lock.
        jdbc.createStatement().use { stmt ->
            stmt.execute("LOCK TABLE $physIdent.schema_version IN ACCESS SHARE MODE")
        }
        reverifyTrustedSchemaTargetAfterLock(jdbc, target, requireSchemaVersion = true)
        val catalog = PostgresSchemaCatalog.afterLockOrInstallForNamespace(
            connection = jdbc,
            namespaceOid = target.namespaceOid,
            schema = target.schemaName,
        )
        val acl = catalog.rereadAclProjection(
            connection = jdbc,
            requestedRoles = setOf(roleName),
            includeDefaultReaderIfPresent = true,
        )
        when (observeSchemaVersionColumnLayout(jdbc, catalog.namespaceOid)) {
            SchemaVersionColumnLayout.SemVerFiveColumn -> {
                check(roleName != acl.currentUserName) {
                    "Read-only SQL role '$roleName' must be distinct from runtime writer role '${acl.currentUserName}'."
                }
                requireRuntimeSchemaVersionWithCatalog(
                    connection = jdbc,
                    projection = catalog.requireProjection(),
                    expectedDatabase = database.config.database,
                    spec = versionSpec,
                    aclProjection = acl,
                    verifyAcl = true,
                    writerRoleName = acl.currentUserName,
                    customReadOnlyRole = roleName,
                )
                val acceptedExtras = requireCoreSchemaBody(
                    connection = jdbc,
                    catalog = catalog,
                    mode = SchemaValidationMode.RUNTIME_SUBSET,
                    aclProjection = acl,
                    customReadOnlyRole = roleName,
                )
                verifyNoV24TransitionLeftoversInRuntimeSubset(jdbc, catalog.schema, catalog.namespaceOid)
                val report = SchemaReaderPrivileges.verify(acl, customReadOnlyRole = roleName)
                val closureDifferences = SchemaWriterPrivileges.verifyAclClosure(
                    projection = acl,
                    writerRoleName = acl.currentUserName,
                    customReadOnlyRole = roleName,
                    readerClosureMode = ReaderClosureMode.STRICT_WHITELIST,
                )
                val extraAclDifferences = SchemaWriterPrivileges.verifyExtraObjectPrivileges(
                    projection = acl,
                    acceptedExtras = acceptedExtras,
                    writerRoleName = acl.currentUserName,
                    customReadOnlyRole = roleName,
                )
                check(report.isValid && closureDifferences.isEmpty() && extraAclDifferences.isEmpty()) {
                    formatReaderDifferences(catalog.schema, report, closureDifferences + extraAclDifferences)
                }
            }
            SchemaVersionColumnLayout.LegacyTwoColumn -> {
                verifyReadOnlySqlRoleInTransitionL(
                    connection = jdbc,
                    catalog = catalog,
                    acl = acl,
                    expectedDatabase = database.config.database,
                    spec = versionSpec,
                    roleName = roleName,
                )
            }
            SchemaVersionColumnLayout.Unknown -> error(
                "Read-only SQL privilege verification failed: unrecognized schema_version layout in '${catalog.schema}'.",
            )
        }
    }
}

private fun validateMigrateRoles(
    appRole: String?,
    readOnlyRole: String?,
): Triple<String?, String?, Set<String>> {
    val resolvedAppRole = appRole?.trim()?.takeIf(String::isNotEmpty)
    val resolvedRoRole = readOnlyRole?.trim()?.takeIf(String::isNotEmpty)
    if (resolvedAppRole != null) {
        require('\u0000' !in resolvedAppRole) { "App role name must not contain NUL bytes." }
        require(resolvedAppRole != DefaultReadOnlyRoleName) {
            "Default read-only role '$DefaultReadOnlyRoleName' cannot be used as runtime writer role."
        }
    }
    if (resolvedRoRole != null) {
        require('\u0000' !in resolvedRoRole) { "Read-only SQL role name must not contain NUL bytes." }
    }
    if (resolvedAppRole != null && resolvedRoRole != null) {
        require(resolvedAppRole != resolvedRoRole) {
            "Configured app role and read-only SQL role must be distinct (both were '$resolvedAppRole')."
        }
    }
    val requestedRoles = buildSet {
        if (resolvedAppRole != null) add(resolvedAppRole)
        if (resolvedRoRole != null) add(resolvedRoRole)
    }
    return Triple(resolvedAppRole, resolvedRoRole, requestedRoles)
}

private fun applyRemainingBudget(jdbc: Connection, deadline: TimeSource.Monotonic.ValueTimeMark) {
    val remainingMs = (-deadline.elapsedNow()).inWholeMilliseconds
    check(remainingMs > 0L) {
        "Migration exceeded ${MigrateStatementBudgetSeconds}s statement budget; rolling back."
    }
    jdbc.createStatement().use { stmt ->
        stmt.execute("SET LOCAL statement_timeout = '${remainingMs}ms'")
    }
}

private fun preResolveTrustedSchemaTarget(
    connection: Connection,
    expectedDatabase: String,
    targetSchema: String?,
    requireSchemaVersion: Boolean,
    versionSpec: KodexPersistenceVersionSpec,
): TrustedSchemaTarget {
    val requested = targetSchema?.takeIf(String::isNotBlank)
        ?: connection.schema?.takeIf(String::isNotBlank)
        ?: connection.createStatement().use { stmt ->
            stmt.executeQuery("SELECT pg_catalog.current_schema()").use { rs ->
                check(rs.next())
                checkNotNull(rs.getString(1)) { "No current PostgreSQL schema is active." }
            }
        }
    require('\u0000' !in requested) { "PostgreSQL schema name must not contain NUL bytes." }

    return connection.withBuiltinSearchPath {
        val (dbOid, dbName) = connection.createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT d.oid, d.datname FROM pg_catalog.pg_database d WHERE d.datname = pg_catalog.current_database()",
            ).use { rs ->
                check(rs.next()) { "Unable to resolve active PostgreSQL database identity." }
                rs.getLong(1) to rs.getString(2)
            }
        }
        check(dbName == expectedDatabase) {
            "Connected PostgreSQL database '$dbName' does not match configured database '$expectedDatabase'."
        }

        val (namespaceOid, schemaName) = connection.prepareStatement(
            "SELECT oid, nspname FROM pg_catalog.pg_namespace WHERE nspname::pg_catalog.text OPERATOR(pg_catalog.=) ?",
        ).use { stmt ->
            stmt.setString(1, requested)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "PostgreSQL schema '$requested' does not exist." }
                val resolved = rs.getLong(1) to rs.getString(2)
                check(!rs.next()) { "Ambiguous pg_namespace match for PostgreSQL schema '$requested'." }
                resolved
            }
        }
        check(connection.isTrustedSchemaNamespace(namespaceOid, schemaName)) {
            "PostgreSQL schema '$schemaName' (oid=$namespaceOid) is not a trusted namespace."
        }

        val schemaVersionOid = connection.prepareStatement(
            """
            SELECT oid, relkind::pg_catalog.text, relpersistence::pg_catalog.text
            FROM pg_catalog.pg_class
            WHERE relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
              AND relname OPERATOR(pg_catalog.=) 'schema_version'
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, namespaceOid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) {
                    null
                } else {
                    val oid = rs.getLong(1)
                    val kind = rs.getString(2)
                    val persistence = rs.getString(3)
                    check(kind == "r" && persistence == "p") {
                        "PostgreSQL relation '$schemaName.schema_version' must be an ordinary permanent table " +
                            "(actual relkind='$kind', relpersistence='$persistence')."
                    }
                    oid
                }
            }
        }
        if (requireSchemaVersion) {
            check(schemaVersionOid != null) {
                "PostgreSQL schema '$schemaName' is missing ordinary permanent table 'schema_version' " +
                    "(expected=${versionSpec.schemaVersion.canonical}, app=${versionSpec.applicationVersion.canonical})."
            }
        }

        TrustedSchemaTarget(
            databaseOid = dbOid,
            databaseName = dbName,
            namespaceOid = namespaceOid,
            schemaName = schemaName,
            schemaVersionOid = schemaVersionOid,
        )
    }
}

private fun reverifyTrustedSchemaTargetAfterLock(
    connection: Connection,
    target: TrustedSchemaTarget,
    requireSchemaVersion: Boolean,
) {
    connection.withBuiltinSearchPath {
        val (dbOid, dbName) = connection.createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT d.oid, d.datname FROM pg_catalog.pg_database d WHERE d.datname = pg_catalog.current_database()",
            ).use { rs ->
                check(rs.next()) { "Unable to verify active PostgreSQL database identity after lock." }
                rs.getLong(1) to rs.getString(2)
            }
        }
        check(dbOid == target.databaseOid && dbName == target.databaseName) {
            "PostgreSQL database identity drifted after lock (expected=${target.databaseName}/${target.databaseOid}, actual=$dbName/$dbOid)."
        }
        check(connection.isTrustedSchemaNamespace(target.namespaceOid, target.schemaName)) {
            "PostgreSQL schema '${target.schemaName}' (oid=${target.namespaceOid}) failed post-lock trust verification."
        }
        if (requireSchemaVersion) {
            val expectedOid = checkNotNull(target.schemaVersionOid)
            val matches = connection.prepareStatement(
                """
                SELECT oid
                FROM pg_catalog.pg_class
                WHERE relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                  AND relname OPERATOR(pg_catalog.=) 'schema_version'
                  AND relkind OPERATOR(pg_catalog.=) 'r'::pg_catalog."char"
                  AND relpersistence OPERATOR(pg_catalog.=) 'p'::pg_catalog."char"
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, target.namespaceOid)
                stmt.executeQuery().use { rs -> rs.next() && rs.getLong(1) == expectedOid && !rs.next() }
            }
            check(matches) {
                "Table '${target.schemaName}.schema_version' OID drifted after lock (expected oid=$expectedOid)."
            }
        }
    }
}

/**
 * Rejects leftover `0.24.0` rolling-transition artifacts (`<schema>_v24_app`, `<schema>_v24_ro`,
 * `kodex_v24_*` relations/functions/triggers/constraints, and `kodex_expand_*` constraints) in
 * finalized `F` state while allowing future RMF38 `RUNTIME_SUBSET` Rule #4 `kodex_expand_*`
 * triggers/functions that already passed [evaluateManagedSchema] + [SchemaWriterPrivileges.verifyExtraObjectPrivileges].
 */
private fun verifyNoV24TransitionLeftoversInRuntimeSubset(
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
                  AND pg_catalog.starts_with(c.relname::pg_catalog.text, 'kodex_v24_')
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
                  AND pg_catalog.starts_with(p.proname::pg_catalog.text, 'kodex_v24_')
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
                  AND pg_catalog.starts_with(t.tgname::pg_catalog.text, 'kodex_v24_')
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
 * Inspects the target namespace strictly by OID for any object colliding with the union of current
 * and historical managed, retired, legacy sessions/ACP, scheduler, directory, and special Kodex
 * objects (relations, views, sequences, indexes, function overloads, and non-relation types).
 * Unrelated third-party objects in the same schema are never flagged.
 */
private fun findManagedVacuumConflicts(
    connection: Connection,
    catalog: PostgresSchemaCatalog,
): List<String> = buildList {
    val seenRelations = HashSet<String>()
    for (name in VacuumCheckedRelations.sorted()) {
        val relation = catalog.catalogRelations.relations[name]
        if (relation != null && seenRelations.add(name)) {
            add("relation(${relation.kind}):$name")
        }
    }
    for (name in VacuumCheckedRelations.sorted()) {
        if (name !in seenRelations && name in catalog.catalogRelations.sequences) {
            add("sequence:$name")
        }
    }

    catalog.withBuiltinSearchPath(connection) {
        connection.prepareStatement(
            """
            SELECT c.relname::pg_catalog.text
            FROM pg_catalog.pg_class AS c
            WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
              AND c.relkind IN ('i'::pg_catalog."char", 'I'::pg_catalog."char")
            ORDER BY c.relname::pg_catalog.text
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, catalog.namespaceOid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val indexName = rs.getString(1)
                    if (indexName in VacuumCheckedIndexes) {
                        add("index:$indexName")
                    }
                }
            }
        }

        connection.prepareStatement(
            """
            SELECT p.proname::pg_catalog.text,
                   pg_catalog.pg_get_function_identity_arguments(p.oid)::pg_catalog.text
            FROM pg_catalog.pg_proc AS p
            WHERE p.pronamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
            ORDER BY p.proname::pg_catalog.text, p.oid
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, catalog.namespaceOid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val functionName = rs.getString(1)
                    if (functionName in VacuumCheckedFunctions) {
                        val identityArgs = rs.getString(2).orEmpty()
                        add("function:$functionName($identityArgs)")
                    }
                }
            }
        }

        connection.prepareStatement(
            """
            SELECT t.typname::pg_catalog.text, t.typtype::pg_catalog.text
            FROM pg_catalog.pg_type AS t
            WHERE t.typnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
              AND t.typrelid OPERATOR(pg_catalog.=) 0::pg_catalog.oid
              AND t.typelem OPERATOR(pg_catalog.=) 0::pg_catalog.oid
            ORDER BY t.typname::pg_catalog.text
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, catalog.namespaceOid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val typeName = rs.getString(1)
                    if (typeName in VacuumCheckedTypes) {
                        add("type(${rs.getString(2)}):$typeName")
                    }
                }
            }
        }
    }
}

private fun requireCoreSchemaBody(
    connection: Connection,
    catalog: PostgresSchemaCatalog,
    mode: SchemaValidationMode,
    aclProjection: SchemaAclProjection?,
    customReadOnlyRole: String?,
): AcceptedRuntimeSubsetExtras {
    catalog.rejectLegacySessions()
    check(connection.isTrustedSchemaNamespace(catalog.namespaceOid, catalog.schema)) {
        "PostgreSQL schema '${catalog.schema}' (oid=${catalog.namespaceOid}) is not a trusted namespace."
    }

    // Both cloud-v29-verify.sql and frozen cloud-v29-isolation.sql are retired from runtime startup
    // execution under RL33 §8 (because agent_history_position(integer, bigint) now excludes all
    // CompactionPoint rows): trusted namespace, all 35 managed tables, 2 views, closed 9-policy
    // RLS closure, all 13 managed functions, and the ACL matrix are enforced declaratively via
    // isTrustedSchemaNamespace + evaluateManagedSchema + SchemaWriterPrivileges.
    // Do not filter or suppress Pending* expectations; every unresolved or drifted item must fail explicitly.
    val evaluation = evaluateManagedSchema(
        projection = catalog.requireProjection(),
        retiredRelations = AllRetiredRelations,
        mode = mode,
        aclProjection = aclProjection,
        customReadOnlyRole = customReadOnlyRole,
    )
    check(evaluation.allDifferences.isEmpty()) {
        formatSchemaDifferences(catalog.schema, evaluation.allDifferences)
    }

    requireSingletonDataRows(connection, catalog)
    return evaluation.acceptedExtras
}

private fun requireSingletonDataRows(connection: Connection, catalog: PostgresSchemaCatalog) {
    val s = quotePostgresIdentifier(catalog.schema)
    catalog.withBuiltinSearchPath(connection) {
        connection.createStatement().use { stmt ->
            stmt.executeQuery("SELECT 1 FROM $s.cloud_backend_metadata WHERE singleton_key = 1").use { rs ->
                check(rs.next() && !rs.next()) {
                    "Missing or non-unique backend identity in '${catalog.schema}.cloud_backend_metadata'."
                }
            }
            stmt.executeQuery(
                """
                SELECT (SELECT count(*) FROM $s.cloud_system_policy) = 1
                   AND EXISTS (SELECT FROM $s.cloud_system_policy WHERE singleton IS TRUE)
                """.trimIndent(),
            ).use { rs ->
                check(rs.next() && rs.getBoolean(1)) {
                    "PostgreSQL schema '${catalog.schema}' is not current. Missing singleton cloud_system_policy row."
                }
            }
        }
    }
}

private fun verifySchemaVersionPrivileges(
    acl: SchemaAclProjection,
    resolvedAppRole: String?,
    resolvedRoRole: String?,
) {
    val writerRole = resolvedAppRole ?: acl.currentUserName
    val migrationRole = acl.currentUserName.takeIf { resolvedAppRole != null && it != resolvedAppRole }
    val versionAclReport = SchemaWriterPrivileges.verifySchemaVersionPrivileges(
        projection = acl,
        writerRoleName = writerRole,
        customReadOnlyRole = resolvedRoRole,
        migrationRoleName = migrationRole,
    )
    check(versionAclReport.isValid) { versionAclReport.formatSummary(acl.schema.schemaName) }
}

private fun verifyStartupPrivileges(
    acl: SchemaAclProjection,
    acceptedExtras: AcceptedRuntimeSubsetExtras,
) {
    val fullReport = SchemaWriterPrivileges.verifyFullMatrix(
        projection = acl,
        writerRoleName = acl.currentUserName,
        customReadOnlyRole = null,
        migrationRoleName = null,
        readerClosureMode = ReaderClosureMode.ALLOW_SAFE_NON_PRIVILEGED_READERS,
    )
    val extraAclDiffs = SchemaWriterPrivileges.verifyExtraObjectPrivileges(
        projection = acl,
        acceptedExtras = acceptedExtras,
        writerRoleName = acl.currentUserName,
        customReadOnlyRole = null,
    )
    check(fullReport.isValid && extraAclDiffs.isEmpty()) {
        formatAclMatrixDifferences(acl.schema.schemaName, fullReport, extraAclDiffs)
    }
}

private fun verifyMigrationPrivileges(
    acl: SchemaAclProjection,
    resolvedAppRole: String?,
    resolvedRoRole: String?,
) {
    val writerRole = resolvedAppRole ?: acl.currentUserName
    val migrationRole = acl.currentUserName.takeIf { resolvedAppRole != null && it != resolvedAppRole }
    val fullReport = SchemaWriterPrivileges.verifyFullMatrix(
        projection = acl,
        writerRoleName = writerRole,
        customReadOnlyRole = resolvedRoRole,
        migrationRoleName = migrationRole,
        readerClosureMode = ReaderClosureMode.STRICT_WHITELIST,
    )
    check(fullReport.isValid) { formatAclMatrixDifferences(acl.schema.schemaName, fullReport) }
}

private fun formatDifference(diff: SchemaDifference): String =
    "${diff.objectType}[${diff.objectName}].${diff.field}: expected=${diff.expected}, actual=${diff.actual}"

private fun formatSchemaDifferences(schema: String, differences: List<SchemaDifference>): String {
    val preview = differences.take(20).joinToString("; ", transform = ::formatDifference)
    val suffix = if (differences.size > 20) "; ... (+${differences.size - 20} more)" else ""
    return "PostgreSQL schema '$schema' failed declarative schema validation (${differences.size} differences): " +
        "$preview$suffix"
}

private fun formatReaderDifferences(
    schema: String,
    report: ReaderPrivilegeReport,
    closureDifferences: List<SchemaDifference> = emptyList(),
): String {
    val diffs = report.allDifferences + closureDifferences
    val preview = diffs.take(20).joinToString("; ", transform = ::formatDifference)
    val suffix = if (diffs.size > 20) "; ... (+${diffs.size - 20} more)" else ""
    val target = report.customReaderRoleName ?: report.defaultReaderRoleName ?: "PUBLIC"
    return "Read-only SQL privilege verification failed for '$target' on schema '$schema' " +
        "(${diffs.size} differences): $preview$suffix"
}

private fun formatAclMatrixDifferences(
    schema: String,
    report: FullAclMatrixReport,
    extraDifferences: List<SchemaDifference> = emptyList(),
): String {
    val diffs = report.allDifferences + extraDifferences
    val preview = diffs.take(20).joinToString("; ", transform = ::formatDifference)
    val suffix = if (diffs.size > 20) "; ... (+${diffs.size - 20} more)" else ""
    return "PostgreSQL privilege matrix verification failed on schema '$schema' " +
        "(writer='${report.writerReport.writerRoleName}', ${diffs.size} differences): $preview$suffix"
}
