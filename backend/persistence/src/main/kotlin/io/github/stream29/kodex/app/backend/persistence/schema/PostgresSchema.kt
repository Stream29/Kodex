package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.agentstorage.postgres.CorePrivateTables
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.scheduler.postgres.scheduledJobsDdl
import java.sql.Connection
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking

private const val SubagentDirectory: String = "subagent_directory"
private const val SchemaInitLockNamespace: String = "kodex.schema.init"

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

internal val ManagedPrivateTables: Set<String> = CorePrivateTables + CloudPrivateTables + SubagentDirectory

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
)

private val AllRetiredRelations: Set<String> = RetiredTables + RetiredLegacyAcpRelations

private val CoreRelations: Set<String> = ManagedPrivateTables + setOf("schema_version") + PublicReadOnlyRelations

private data class TrustedSchemaTarget(
    val databaseOid: Long,
    val databaseName: String,
    val namespaceOid: Long,
    val schemaName: String,
    val schemaVersionOid: Long?,
)

private fun resource(name: String): String =
    checkNotNull(PostgresSchemaCatalog::class.java.getResource("/$name.sql")).readText()

private fun qualifyScheduledJobsDdl(schemaIdent: String): List<String> =
    scheduledJobsDdl.map { statement ->
        statement
            .replace("CREATE SEQUENCE scheduler_ticket_seq", "CREATE SEQUENCE $schemaIdent.scheduler_ticket_seq")
            .replace("CREATE TABLE scheduled_jobs", "CREATE TABLE $schemaIdent.scheduled_jobs")
            .replace("ON scheduled_jobs ", "ON $schemaIdent.scheduled_jobs ")
    }

/**
 * Composes PG33 final-state fresh-schema DDL in acyclic module-owned dependency order:
 * 1. `schema_version` singleton row + trusted target-first `search_path` + backend identity
 *    (`/kodex-fresh-identity.sql`: `tenants`, `users`, fixed-identity triggers, two pure
 *    `IMMUTABLE` payload validators);
 * 2. Core tables (`/kodex-fresh-core-tables.sql`, owned by `:agent-core-storage-postgres`);
 * 3. Scheduler final-state DDL (`scheduledJobsDdl`, owned by `:scheduler-postgres`);
 * 4. Cloud tables (`/kodex-fresh-cloud-tables.sql`, owned by `:backend-persistence`);
 * 5. Core functions, views, catalog projection, RLS, and core triggers including
 *    `agents_require_owner` (`/kodex-fresh-core-code.sql`, owned by `:agent-core-storage-postgres`);
 * 6. Cloud functions, RLS policies, and remaining cross-table triggers
 *    (`/kodex-fresh-cloud-code.sql`, owned by `:backend-persistence`);
 * 7. `PUBLIC` privilege revocations across all managed tables, views, and sequences.
 */
internal fun coreDdlForSchema(
    schema: String,
    loader: FreshSchemaDdlLoader = DefaultFreshSchemaDdlLoader,
): List<String> {
    val s = quotePostgresIdentifier(schema)
    val privateTableList = (ManagedPrivateTables - SubagentDirectory + "schema_version")
        .joinToString { "$s.${quotePostgresIdentifier(it)}" }
    val publicReadOnlyTableList = PublicReadOnlyRelations
        .joinToString { "$s.${quotePostgresIdentifier(it)}" }
    return buildList {
        add("CREATE TABLE $s.schema_version (singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton), version INTEGER NOT NULL)")
        add("INSERT INTO $s.schema_version (version) VALUES ($PostgresSchemaVersion)")
        add("SET LOCAL search_path TO $s, pg_catalog, pg_temp")
        add(loader.identitySql())
        add(loader.coreTablesSql())
        addAll(qualifyScheduledJobsDdl(s))
        add(loader.cloudTablesSql())
        add(loader.coreCodeSql())
        add(loader.cloudCodeSql())
        add("REVOKE ALL PRIVILEGES ON TABLE $privateTableList FROM PUBLIC")
        add("REVOKE ALL PRIVILEGES ON TABLE $publicReadOnlyTableList FROM PUBLIC")
        add("REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA $s FROM PUBLIC")
    }
}

/** Predecessor PostgreSQL schema version (v32 email verification) requiring offline v32 -> v33 migration before startup. */
internal const val PredecessorSchemaVersion: Int = 32

/** Target PostgreSQL schema version for the Cloud JVM Backend store (v29 -> v30 -> v31 -> v32 -> v33 binding generation & manual compact receipts). */
public const val PostgresSchemaVersion: Int = 33

/** Lock wait timeout (< statement budget < socket timeout < Job 600s deadline) for migrate only. */
public const val MigrateLockTimeoutSeconds: Int = 30

/** Total SQL statement budget (< socket timeout < Job 600s deadline) for migrate only. */
public const val MigrateStatementBudgetSeconds: Int = 420

/** Socket read timeout applied only to the dedicated migrate connection. */
public const val MigrateSocketTimeoutSeconds: Int = 480

/**
 * Verifies an existing v33 schema in strict [SchemaValidationMode.EXACT] mode without writing
 * (rejects empty schemas). Holds the DBXYZ two-`int4` session advisory lock across both segments
 * to exclude concurrent maintenance while releasing the short `ACCESS EXCLUSIVE` lock on
 * `schema_version` before opening a separate `REPEATABLE READ READ ONLY` snapshot for catalog
 * backfill parity scans.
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
 * Initializes a fresh empty schema directly to v33 using the module-owned final-state fresh DDL,
 * or verifies an existing v33 schema idempotently in strict [SchemaValidationMode.EXACT] mode
 * (zero writes; rejects all unmatched objects including `INVALID` indexes).
 *
 * When [verifyOnly] is `true`, empty schemas are also rejected and verification executes in two
 * serialized segments under the DBXYZ two-`int4` advisory lock
 * `(pg_catalog.hashtext('kodex.schema.init'), namespaceOid::oid::int4)`:
 * 1. Short `ACCESS EXCLUSIVE` lock on `schema_version` for Exact structure + ACL verification;
 * 2. After releasing AX, a separate `REPEATABLE READ READ ONLY` snapshot (locking `schema_version`
 *    `ACCESS SHARE` before taking its snapshot) for catalog backfill parity scans.
 */
public fun migrateKodexPostgresSchema(
    database: PostgresDatabase,
    appRole: String? = null,
    readOnlyRole: String? = null,
    verifyOnly: Boolean = false,
) {
    val (resolvedAppRole, resolvedRoRole, requestedRoles) = validateMigrateRoles(appRole, readOnlyRole)
    if (verifyOnly) {
        runOnlineVerifyOnlyExact(
            database = database,
            resolvedAppRole = resolvedAppRole,
            resolvedRoRole = resolvedRoRole,
            requestedRoles = requestedRoles,
        )
        return
    }

    val budgetDeadline = TimeSource.Monotonic.markNow() + MigrateStatementBudgetSeconds.seconds
    database.transaction {
        val jdbc = connection.connection as Connection
        jdbc.createStatement().use { stmt ->
            stmt.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            stmt.execute("SET LOCAL lock_timeout = '${MigrateLockTimeoutSeconds}s'")
        }
        applyRemainingBudget(jdbc, budgetDeadline)

        val target = preResolveTrustedSchemaTarget(
            connection = jdbc,
            expectedDatabase = database.config.database,
            targetSchema = database.config.schema,
            requireSchemaVersion = false,
        )
        acquireSchemaInitXactLock(jdbc, target.namespaceOid)
        applyRemainingBudget(jdbc, budgetDeadline)
        reverifyTrustedSchemaTargetAfterLock(jdbc, target, requireSchemaVersion = false)

        var catalog = PostgresSchemaCatalog.fromRelations(
            readCatalogRelationsForNamespace(jdbc, target.namespaceOid, target.schemaName),
        )
        catalog.rejectLegacySessions()
        val s = quotePostgresIdentifier(catalog.schema)
        val existing = managedExistingRelations(catalog)

        if (existing.isEmpty()) {
            // Reject any leftover objects in the target schema before installing fresh DDL.
            rejectLeftoverSchemaObjectsBeforeFreshInit(jdbc, target.namespaceOid, target.schemaName)
            val ddl = coreDdlForSchema(catalog.schema)
            catalog.withTrustedSearchPath(jdbc) {
                jdbc.createStatement().use { stmt -> ddl.forEach { stmt.execute(it) } }
            }
            applyRemainingBudget(jdbc, budgetDeadline)
            installSubagentDirectory(jdbc, catalog)
            applyRemainingBudget(jdbc, budgetDeadline)

            // Rebuild full structural and ACL projections after DDL and optional directory installation.
            catalog = catalog.rereadAfterLockOrInstall(jdbc)
            val preGrantAcl = catalog.rereadAclProjection(
                connection = jdbc,
                requestedRoles = requestedRoles,
                includeDefaultReaderIfPresent = true,
            )
            // Apply unified fresh-schema revokes and grants under pg_catalog, pg_temp and re-read
            // BOTH structural and ACL projections immediately before Exact verification.
            val applyResult = SchemaAclFreshInitializer.applyFreshBootstrapAndReread(
                connection = jdbc,
                projection = preGrantAcl,
                appRole = resolvedAppRole,
                readOnlyRole = resolvedRoRole,
            )
            applyRemainingBudget(jdbc, budgetDeadline)

            val postGrantCatalog = catalog.rereadAfterLockOrInstall(jdbc)
            requireCoreSchema(
                connection = jdbc,
                catalog = postGrantCatalog,
                mode = SchemaValidationMode.EXACT,
                aclProjection = applyResult.updatedProjection,
                customReadOnlyRole = resolvedRoRole,
            )
            verifyMigrationPrivileges(applyResult.updatedProjection, resolvedAppRole, resolvedRoRole)
            return@transaction
        }

        check(catalog.hasRelation("schema_version")) {
            "Cannot migrate PostgreSQL schema '${catalog.schema}': schema_version is missing (found $existing)."
        }
        jdbc.createStatement().use { stmt -> stmt.execute("LOCK TABLE $s.schema_version IN ACCESS EXCLUSIVE MODE") }
        applyRemainingBudget(jdbc, budgetDeadline)
        reverifyTrustedSchemaTargetAfterLock(jdbc, target, requireSchemaVersion = target.schemaVersionOid != null)

        val version = readSchemaVersionNumber(jdbc, catalog)
        when (version) {
            PostgresSchemaVersion -> {
                // Verify-only re-entry: no DDL, GRANT, REVOKE or UPDATE.
                val postLockCatalog = catalog.rereadAfterLockOrInstall(jdbc)
                postLockCatalog.rejectLegacySessions()
                val postLockAcl = postLockCatalog.rereadAclProjection(
                    connection = jdbc,
                    requestedRoles = requestedRoles,
                    includeDefaultReaderIfPresent = true,
                )
                requireCoreSchema(
                    connection = jdbc,
                    catalog = postLockCatalog,
                    mode = SchemaValidationMode.EXACT,
                    aclProjection = postLockAcl,
                    customReadOnlyRole = resolvedRoRole,
                )
                verifyCatalogBackfillParity(jdbc, postLockCatalog)
                verifyMigrationPrivileges(postLockAcl, resolvedAppRole, resolvedRoRole)
            }
            PredecessorSchemaVersion -> error(
                "Automatic upgrade from PostgreSQL schema v$PredecessorSchemaVersion to v$PostgresSchemaVersion on " +
                    "'${catalog.schema}' is not supported. Run scripts/maintenance/v$PredecessorSchemaVersion-to-v$PostgresSchemaVersion.sql " +
                    "(provider binding_generation & manual compact receipts) before verifying v$PostgresSchemaVersion.",
            )
            else -> error(
                "Unsupported PostgreSQL schema version v$version on '${catalog.schema}'. " +
                    "Automatic upgrade is disabled; expected v$PostgresSchemaVersion. For older schemas, apply the " +
                    "offline migrations sequentially through v29 -> v30 (UUID identity) -> v31 (revert clock) -> " +
                    "v$PredecessorSchemaVersion (email verification) -> v$PostgresSchemaVersion " +
                    "(binding generation & manual compact receipts) before verifying v$PostgresSchemaVersion.",
            )
        }
    }
}

/**
 * Validates the existing core schema in [SchemaValidationMode.RUNTIME_SUBSET] mode without issuing
 * writes. Pre-resolves trusted database/schema identity, then opens a fresh `REPEATABLE READ READ ONLY`
 * transaction that locks `<schema>.schema_version IN ACCESS SHARE MODE` before acquiring its first
 * snapshot, and re-verifies identity, version=33 singleton, structure, and raw+effective privileges
 * within that single snapshot.
 */
public fun requireKodexPostgresSchema(database: PostgresDatabase) {
    val target = database.transaction {
        val jdbc = connection.connection as Connection
        jdbc.createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY") }
        preResolveTrustedSchemaTarget(
            connection = jdbc,
            expectedDatabase = database.config.database,
            targetSchema = database.config.schema,
            requireSchemaVersion = true,
        )
    }
    val quotedSchema = quotePostgresIdentifier(target.schemaName)
    database.transaction {
        val jdbc = connection.connection as Connection
        jdbc.createStatement().use { stmt ->
            stmt.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            // Acquire ACCESS SHARE before any SELECT so the RR snapshot begins strictly post-lock.
            stmt.execute("LOCK TABLE $quotedSchema.schema_version IN ACCESS SHARE MODE")
        }
        reverifyTrustedSchemaTargetAfterLock(jdbc, target, requireSchemaVersion = true)
        val catalog = PostgresSchemaCatalog.afterLockOrInstallForNamespace(
            connection = jdbc,
            namespaceOid = target.namespaceOid,
            schema = target.schemaName,
        )
        val acl = catalog.rereadAclProjection(
            connection = jdbc,
            requestedRoles = emptySet(),
            includeDefaultReaderIfPresent = true,
        )
        val acceptedExtras = requireCoreSchema(
            connection = jdbc,
            catalog = catalog,
            mode = SchemaValidationMode.RUNTIME_SUBSET,
            aclProjection = acl,
            customReadOnlyRole = null,
        )
        verifyStartupPrivileges(acl, acceptedExtras)
    }
}

/**
 * Verifies effective (including inherited and `PUBLIC`) privileges for [roleName] in [database]'s
 * target schema strictly by namespace and relation OIDs under [SchemaValidationMode.RUNTIME_SUBSET]
 * without modifying PostgreSQL state. Pre-resolves trusted database/schema identity, then opens a
 * fresh `REPEATABLE READ READ ONLY` transaction locking `<schema>.schema_version IN ACCESS SHARE MODE`
 * before taking its snapshot, and re-verifies identity, version=33 singleton, structure, and
 * read-only + extra-object ACL boundaries.
 */
public fun verifyReadOnlySqlRole(
    database: PostgresDatabase,
    roleName: String,
) {
    require(roleName.isNotBlank() && '\u0000' !in roleName) {
        "Read-only SQL role name must not be blank or contain NUL bytes."
    }
    val target = database.transaction {
        val jdbc = connection.connection as Connection
        jdbc.createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY") }
        preResolveTrustedSchemaTarget(
            connection = jdbc,
            expectedDatabase = database.config.database,
            targetSchema = database.config.schema,
            requireSchemaVersion = true,
        )
    }
    val quotedSchema = quotePostgresIdentifier(target.schemaName)
    database.transaction {
        val jdbc = connection.connection as Connection
        jdbc.createStatement().use { stmt ->
            stmt.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            // Acquire ACCESS SHARE before any SELECT so the RR snapshot begins strictly post-lock.
            stmt.execute("LOCK TABLE $quotedSchema.schema_version IN ACCESS SHARE MODE")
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
        val acceptedExtras = requireCoreSchema(
            connection = jdbc,
            catalog = catalog,
            mode = SchemaValidationMode.RUNTIME_SUBSET,
            aclProjection = acl,
            customReadOnlyRole = roleName,
        )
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

private fun runOnlineVerifyOnlyExact(
    database: PostgresDatabase,
    resolvedAppRole: String?,
    resolvedRoRole: String?,
    requestedRoles: Set<String>,
) {
    val budgetDeadline = TimeSource.Monotonic.markNow() + MigrateStatementBudgetSeconds.seconds
    runBlocking {
        database.withCancelableConnection(
            prepare = { jdbc ->
                val originalAutoCommit = jdbc.autoCommit
                var sessionLockNamespaceOid: Long? = null
                var primaryError: Throwable? = null
                try {
                    jdbc.autoCommit = false

                    // Pre-resolve trusted database/schema and reject empty schemas immediately.
                    jdbc.createStatement().use { stmt ->
                        stmt.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY")
                        stmt.execute("SET LOCAL lock_timeout = '${MigrateLockTimeoutSeconds}s'")
                    }
                    applyRemainingBudget(jdbc, budgetDeadline)
                    val target = preResolveTrustedSchemaTarget(
                        connection = jdbc,
                        expectedDatabase = database.config.database,
                        targetSchema = database.config.schema,
                        requireSchemaVersion = true,
                    )
                    jdbc.commit()

                    val quotedSchema = quotePostgresIdentifier(target.schemaName)

                    // Segment 1: acquire session-scoped two-int4 advisory lock (excluding concurrent
                    // maintenance across both segments) + short AX lock on schema_version to verify
                    // Exact structure and ACLs, then commit to release AX before the parity scan.
                    jdbc.createStatement().use { stmt ->
                        stmt.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                        stmt.execute("SET LOCAL lock_timeout = '${MigrateLockTimeoutSeconds}s'")
                    }
                    applyRemainingBudget(jdbc, budgetDeadline)
                    acquireSchemaInitSessionLock(jdbc, target.namespaceOid)
                    sessionLockNamespaceOid = target.namespaceOid
                    applyRemainingBudget(jdbc, budgetDeadline)

                    jdbc.createStatement().use { stmt ->
                        stmt.execute("LOCK TABLE $quotedSchema.schema_version IN ACCESS EXCLUSIVE MODE")
                    }
                    applyRemainingBudget(jdbc, budgetDeadline)
                    reverifyTrustedSchemaTargetAfterLock(jdbc, target, requireSchemaVersion = true)

                    val postLockCatalog = PostgresSchemaCatalog.afterLockOrInstallForNamespace(
                        connection = jdbc,
                        namespaceOid = target.namespaceOid,
                        schema = target.schemaName,
                    )
                    postLockCatalog.rejectLegacySessions()
                    val version = readSchemaVersionNumber(jdbc, postLockCatalog)
                    check(version == PostgresSchemaVersion) {
                        "Verify-only exact check requires PostgreSQL schema v$PostgresSchemaVersion on " +
                            "'${postLockCatalog.schema}' (actual=v$version)."
                    }
                    val postLockAcl = postLockCatalog.rereadAclProjection(
                        connection = jdbc,
                        requestedRoles = requestedRoles,
                        includeDefaultReaderIfPresent = true,
                    )
                    requireCoreSchema(
                        connection = jdbc,
                        catalog = postLockCatalog,
                        mode = SchemaValidationMode.EXACT,
                        aclProjection = postLockAcl,
                        customReadOnlyRole = resolvedRoRole,
                    )
                    verifyMigrationPrivileges(postLockAcl, resolvedAppRole, resolvedRoRole)
                    jdbc.commit()

                    // Segment 2: release AX already completed; open a separate RR READ ONLY snapshot
                    // (locking schema_version ACCESS SHARE before snapshot) while still holding the
                    // session advisory lock to exclude parallel maintenance during the parity scan.
                    jdbc.createStatement().use { stmt ->
                        stmt.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
                        stmt.execute("SET LOCAL lock_timeout = '${MigrateLockTimeoutSeconds}s'")
                    }
                    applyRemainingBudget(jdbc, budgetDeadline)
                    jdbc.createStatement().use { stmt ->
                        stmt.execute("LOCK TABLE $quotedSchema.schema_version IN ACCESS SHARE MODE")
                    }
                    reverifyTrustedSchemaTargetAfterLock(jdbc, target, requireSchemaVersion = true)
                    requireSchemaVersionRow(jdbc, postLockCatalog)
                    verifyCatalogBackfillParity(jdbc, postLockCatalog)
                    jdbc.commit()
                } catch (error: Throwable) {
                    primaryError = error
                    runCatching {
                        if (!jdbc.isClosed && !jdbc.autoCommit) jdbc.rollback()
                    }.onFailure { rollbackError ->
                        if (rollbackError !== error) error.addSuppressed(rollbackError)
                    }
                    throw error
                } finally {
                    val lockedNs = sessionLockNamespaceOid
                    if (lockedNs != null && !jdbc.isClosed) {
                        try {
                            releaseSchemaInitSessionLock(jdbc, lockedNs)
                            if (!jdbc.autoCommit) jdbc.commit()
                        } catch (unlockError: Throwable) {
                            runCatching {
                                if (!jdbc.isClosed && !jdbc.autoCommit) jdbc.rollback()
                            }.onFailure { rbError ->
                                if (rbError !== unlockError) unlockError.addSuppressed(rbError)
                            }
                            val primary = primaryError
                            if (primary != null) {
                                if (unlockError !== primary) primary.addSuppressed(unlockError)
                            } else {
                                throw unlockError
                            }
                        }
                    }
                    if (!jdbc.isClosed) {
                        try {
                            jdbc.autoCommit = originalAutoCommit
                        } catch (restoreError: Throwable) {
                            val primary = primaryError
                            if (primary != null) {
                                if (restoreError !== primary) primary.addSuppressed(restoreError)
                            } else {
                                throw restoreError
                            }
                        }
                    }
                }
            },
            afterPrepare = { _, _ -> Unit },
        )
    }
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
            "Untrusted PostgreSQL schema '$schemaName' (oid=$namespaceOid)."
        }

        val schemaVersionOid = connection.prepareStatement(
            """
            SELECT oid, relkind::pg_catalog.text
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
                    check(kind == "r") {
                        "PostgreSQL relation '$schemaName.schema_version' must be an ordinary table (actual relkind='$kind')."
                    }
                    oid
                }
            }
        }
        if (requireSchemaVersion) {
            check(schemaVersionOid != null) {
                "Expected PostgreSQL schema v$PostgresSchemaVersion. Table '$schemaName.schema_version' is missing."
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
                  AND relkind OPERATOR(pg_catalog.=) 'r'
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

private fun rejectLeftoverSchemaObjectsBeforeFreshInit(
    connection: Connection,
    namespaceOid: Long,
    schemaName: String,
) {
    val leftovers = connection.withBuiltinSearchPath {
        buildList {
            connection.prepareStatement(
                """
                SELECT relkind::pg_catalog.text, relname
                FROM pg_catalog.pg_class
                WHERE relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                  AND relkind IN ('r', 'p', 'v', 'm', 'S', 'f', 'c', 'i', 'I')
                ORDER BY relkind, relname
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, namespaceOid)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) add("relation(${rs.getString(1)}):${rs.getString(2)}")
                }
            }
            connection.prepareStatement(
                """
                SELECT proname || '(' || pg_catalog.pg_get_function_identity_arguments(oid) || ')'
                FROM pg_catalog.pg_proc
                WHERE pronamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                ORDER BY proname, oid
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, namespaceOid)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) add("function:${rs.getString(1)}")
                }
            }
            connection.prepareStatement(
                """
                SELECT typtype::pg_catalog.text, typname
                FROM pg_catalog.pg_type
                WHERE typnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
                ORDER BY typtype, typname, oid
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, namespaceOid)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) add("type(${rs.getString(1)}):${rs.getString(2)}")
                }
            }
            connection.prepareStatement(
                """
                WITH target AS (SELECT ?::pg_catalog.oid AS oid)
                SELECT 'operator'::pg_catalog.text AS kind, o.oprname::pg_catalog.text AS name
                FROM pg_catalog.pg_operator o, target WHERE o.oprnamespace = target.oid
                UNION ALL
                SELECT 'collation', co.collname::pg_catalog.text
                FROM pg_catalog.pg_collation co, target WHERE co.collnamespace = target.oid
                UNION ALL
                SELECT 'opclass', oc.opcname::pg_catalog.text
                FROM pg_catalog.pg_opclass oc, target WHERE oc.opcnamespace = target.oid
                UNION ALL
                SELECT 'opfamily', ofm.opfname::pg_catalog.text
                FROM pg_catalog.pg_opfamily ofm, target WHERE ofm.opfnamespace = target.oid
                UNION ALL
                SELECT 'conversion', cv.conname::pg_catalog.text
                FROM pg_catalog.pg_conversion cv, target WHERE cv.connamespace = target.oid
                UNION ALL
                SELECT 'statistic_ext', st.stxname::pg_catalog.text
                FROM pg_catalog.pg_statistic_ext st, target WHERE st.stxnamespace = target.oid
                UNION ALL
                SELECT 'ts_config', tc.cfgname::pg_catalog.text
                FROM pg_catalog.pg_ts_config tc, target WHERE tc.cfgnamespace = target.oid
                UNION ALL
                SELECT 'ts_dict', td.dictname::pg_catalog.text
                FROM pg_catalog.pg_ts_dict td, target WHERE td.dictnamespace = target.oid
                UNION ALL
                SELECT 'ts_parser', tp.prsname::pg_catalog.text
                FROM pg_catalog.pg_ts_parser tp, target WHERE tp.prsnamespace = target.oid
                UNION ALL
                SELECT 'ts_template', tt.tmplname::pg_catalog.text
                FROM pg_catalog.pg_ts_template tt, target WHERE tt.tmplnamespace = target.oid
                ORDER BY kind, name
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, namespaceOid)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) add("${rs.getString(1)}:${rs.getString(2)}")
                }
            }
        }
    }
    check(leftovers.isEmpty()) {
        val preview = leftovers.take(20).joinToString(", ")
        val suffix = if (leftovers.size > 20) ", ... (+${leftovers.size - 20} more)" else ""
        "Cannot initialize fresh PostgreSQL schema '$schemaName': target schema contains leftover objects ($preview$suffix)."
    }
}

private fun managedExistingRelations(catalog: PostgresSchemaCatalog): List<String> =
    (CoreRelations + RetiredTables).filter(catalog::hasRelation)

private fun acquireSchemaInitXactLock(connection: Connection, namespaceOid: Long) {
    connection.prepareStatement(
        "SELECT pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtext(?), ?::pg_catalog.oid::pg_catalog.int4)",
    ).use { stmt ->
        stmt.setString(1, SchemaInitLockNamespace)
        stmt.setLong(2, namespaceOid)
        stmt.execute()
    }
}

private fun acquireSchemaInitSessionLock(connection: Connection, namespaceOid: Long) {
    connection.prepareStatement(
        "SELECT pg_catalog.pg_advisory_lock(pg_catalog.hashtext(?), ?::pg_catalog.oid::pg_catalog.int4)",
    ).use { stmt ->
        stmt.setString(1, SchemaInitLockNamespace)
        stmt.setLong(2, namespaceOid)
        stmt.execute()
    }
}

private fun releaseSchemaInitSessionLock(connection: Connection, namespaceOid: Long) {
    connection.prepareStatement(
        "SELECT pg_catalog.pg_advisory_unlock(pg_catalog.hashtext(?), ?::pg_catalog.oid::pg_catalog.int4)",
    ).use { stmt ->
        stmt.setString(1, SchemaInitLockNamespace)
        stmt.setLong(2, namespaceOid)
        stmt.executeQuery().use { rs ->
            check(rs.next() && rs.getBoolean(1)) {
                "Expected active session advisory lock for PostgreSQL namespace OID $namespaceOid on unlock."
            }
        }
    }
}

private fun readSchemaVersionNumber(connection: Connection, catalog: PostgresSchemaCatalog): Int {
    check(catalog.relation("schema_version")?.kind == "r") {
        "PostgreSQL schema '${catalog.schema}' is missing table 'schema_version'."
    }
    val s = quotePostgresIdentifier(catalog.schema)
    return catalog.withBuiltinSearchPath(connection) {
        connection.createStatement().use { stmt ->
            stmt.executeQuery("SELECT singleton, version FROM $s.schema_version").use { rs ->
                check(rs.next() && rs.getBoolean(1)) {
                    "Expected a single singleton=true row in '$s.schema_version'."
                }
                val version = rs.getInt(2)
                check(!rs.next()) { "Expected a single row in '$s.schema_version'." }
                version
            }
        }
    }
}

private fun requireSchemaVersionRow(connection: Connection, catalog: PostgresSchemaCatalog) {
    check(catalog.relation("schema_version")?.kind == "r") {
        "Expected PostgreSQL schema v$PostgresSchemaVersion. Table '${catalog.schema}.schema_version' is missing."
    }
    val s = quotePostgresIdentifier(catalog.schema)
    catalog.withBuiltinSearchPath(connection) {
        connection.createStatement().use { stmt ->
            stmt.executeQuery("SELECT singleton, version FROM $s.schema_version").use { rs ->
                check(rs.next() && rs.getBoolean(1) && rs.getInt(2) == PostgresSchemaVersion && !rs.next()) {
                    "Expected PostgreSQL schema v$PostgresSchemaVersion. Apply the offline migrations sequentially " +
                        "through v29 -> v30 (UUID identity) -> v31 (revert clock) -> " +
                        "v$PredecessorSchemaVersion (email verification) -> v$PostgresSchemaVersion " +
                        "(binding generation & manual compact receipts) before startup."
                }
            }
        }
    }
}

// Keep the validation gate read-only. Only fresh migration installs the optional owner-managed index;
// a split-role deployment can install it as owner separately and grant SELECT only to the backend writer.
private fun installSubagentDirectory(connection: Connection, catalog: PostgresSchemaCatalog) {
    if (connection.autoCommit || connection.isReadOnly ||
        connection.transactionIsolation != Connection.TRANSACTION_READ_COMMITTED
    ) return
    val s = quotePostgresIdentifier(catalog.schema)
    val owner = catalog.withBuiltinSearchPath(connection) {
        connection.prepareStatement(
            """
            SELECT pg_catalog.has_schema_privilege(?::pg_catalog.oid, 'CREATE')
               AND pg_catalog.has_language_privilege('plpgsql', 'USAGE')
               AND count(*) = 2
               AND bool_and(pg_catalog.pg_has_role(current_user, c.relowner, 'USAGE'))
            FROM pg_catalog.pg_class c
            WHERE c.relnamespace = ?::pg_catalog.oid
              AND c.relname IN ('agents', 'agent_commits')
              AND c.relkind = 'r'
            """.trimIndent(),
        ).use { statement ->
            statement.setLong(1, catalog.namespaceOid)
            statement.setLong(2, catalog.namespaceOid)
            statement.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    }
    if (!owner) return
    connection.createStatement().use { statement ->
        statement.execute("LOCK TABLE $s.agents, $s.agent_commits IN SHARE ROW EXCLUSIVE MODE")
    }
    // Another starting migration may have installed the directory while we waited.
    if (PostgresSchemaCatalog.fromRelations(catalog.rereadRelations(connection)).hasRelation(SubagentDirectory)) return
    catalog.withTrustedSearchPath(connection) {
        connection.createStatement().use { statement ->
            statement.execute(resource("subagent-directory"))
        }
    }
}

private fun requireCoreSchema(
    connection: Connection,
    catalog: PostgresSchemaCatalog,
    mode: SchemaValidationMode,
    aclProjection: SchemaAclProjection?,
    customReadOnlyRole: String?,
): AcceptedRuntimeSubsetExtras {
    catalog.rejectLegacySessions()
    requireSchemaVersionRow(connection, catalog)

    // Continue enforcing cloud-v29-isolation.sql (9-policy closure and 3 historical function hashes)
    // strictly inside the trusted target-first search_path with try/finally restore.
    catalog.withTrustedSearchPath(connection) {
        connection.createStatement().use { stmt ->
            stmt.execute(resource("cloud-v29-isolation"))
        }
    }

    // Unified required-contract check first; only remaining unmatched objects are evaluated by mode.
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

private fun verifyCatalogBackfillParity(jdbc: Connection, catalog: PostgresSchemaCatalog) {
    val s = quotePostgresIdentifier(catalog.schema)
    catalog.withBuiltinSearchPath(jdbc) {
        jdbc.createStatement().use { stmt ->
            val mismatch = stmt.executeQuery(
                """
                SELECT count(*) FROM $s.agents a
                WHERE (a.parent_agent_id IS NULL AND a.catalog_frontier IS DISTINCT FROM $s.agent_history_frontier(a.agent_id))
                   OR (a.parent_agent_id IS NOT NULL AND a.catalog_frontier IS NOT NULL)
                """.trimIndent(),
            ).use { rs -> rs.next(); rs.getLong(1) }
            check(mismatch == 0L) { "Catalog frontier mismatch detected on '$s.agents' (count=$mismatch)." }
            val badUsers = stmt.executeQuery(
                """
                SELECT count(*) FROM $s.users u
                WHERE (
                    SELECT count(*) FROM $s.catalog_owner_revision r
                    WHERE r.tenant_id = u.tenant_id AND r.owner_user_id = u.user_id
                ) <> 32
                """.trimIndent(),
            ).use { rs -> rs.next(); rs.getLong(1) }
            check(badUsers == 0L) { "Users missing 32 catalog_owner_revision slots on '$s' (count=$badUsers)." }
            val orphanSlots = stmt.executeQuery(
                """
                SELECT count(*) FROM $s.catalog_owner_revision r
                WHERE NOT EXISTS (
                    SELECT 1 FROM $s.users u WHERE u.tenant_id = r.tenant_id AND u.user_id = r.owner_user_id
                )
                """.trimIndent(),
            ).use { rs -> rs.next(); rs.getLong(1) }
            check(orphanSlots == 0L) { "Orphan catalog_owner_revision rows detected on '$s' (count=$orphanSlots)." }
        }
    }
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
