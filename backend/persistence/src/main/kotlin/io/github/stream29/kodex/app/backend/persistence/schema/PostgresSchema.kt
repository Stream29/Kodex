package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.agentstorage.postgres.CorePrivateTables
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.scheduler.postgres.scheduledJobsDdl
import java.sql.Connection
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val SubagentDirectory: String = "subagent_directory"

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

private const val FreshMigrationLockNamespaceTag: Long = 0x4B445835L // "KDX5"

private fun freshMigrationLockKey(namespaceOid: Long): Long =
    (FreshMigrationLockNamespaceTag shl 32) or (namespaceOid and 0xFFFF_FFFFL)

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
 * Initializes a fresh schema directly to v33 using the module-owned final-state fresh DDL,
 * or verifies an existing v33 schema idempotently (verify-only, no writes). Refuses automatic upgrade
 * of any non-empty older schema, including v29–v32: apply the offline v29 -> v30 (UUID identity),
 * v30 -> v31 (revert clock), v31 -> v32 (email verification), and v32 -> v33 (binding generation &
 * manual compact receipts) migrations first. Role grants and verification run on the same migration
 * connection and transaction before commit.
 */
public fun migrateKodexPostgresSchema(
    database: PostgresDatabase,
    appRole: String? = null,
    readOnlyRole: String? = null,
) {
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

    val budgetDeadline = TimeSource.Monotonic.markNow() + MigrateStatementBudgetSeconds.seconds
    database.transaction {
        val jdbc = connection.connection as Connection
        fun applyRemainingBudget() {
            val remainingMs = (-budgetDeadline.elapsedNow()).inWholeMilliseconds
            check(remainingMs > 0L) {
                "Migration exceeded ${MigrateStatementBudgetSeconds}s statement budget; rolling back."
            }
            jdbc.createStatement().use { stmt ->
                stmt.execute("SET LOCAL statement_timeout = '${remainingMs}ms'")
            }
        }
        jdbc.createStatement().use { stmt ->
            stmt.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            stmt.execute("SET LOCAL lock_timeout = '${MigrateLockTimeoutSeconds}s'")
        }
        applyRemainingBudget()

        var catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
        catalog.rejectLegacySessions()
        val s = quotePostgresIdentifier(catalog.schema)
        var existing = managedExistingRelations(catalog)

        if (existing.isEmpty()) {
            // Serialize concurrent fresh initializations on the same namespace before executing DDL.
            acquireFreshMigrationLock(jdbc, catalog.namespaceOid)
            applyRemainingBudget()
            catalog = PostgresSchemaCatalog.fromRelations(catalog.rereadRelations(jdbc))
            catalog.rejectLegacySessions()
            existing = managedExistingRelations(catalog)
            if (existing.isEmpty()) {
                // Fresh initialization composes module-owned final-state DDL without legacy GUC role grants;
                // the unified ACL matrix below applies all fresh revokes and grants after optional
                // subagent_directory installation.
                val ddl = coreDdlForSchema(catalog.schema)
                catalog.withTrustedSearchPath(jdbc) {
                    jdbc.createStatement().use { stmt -> ddl.forEach { stmt.execute(it) } }
                }
                applyRemainingBudget()
                installSubagentDirectory(jdbc, catalog)
                applyRemainingBudget()

                // Rebuild the full structural projection after all DDL and optional directory installation.
                catalog = catalog.rereadAfterLockOrInstall(jdbc)
                val preGrantAcl = catalog.rereadAclProjection(
                    connection = jdbc,
                    requestedRoles = requestedRoles,
                    includeDefaultReaderIfPresent = true,
                )
                // Apply unified fresh-schema revokes and grants under pg_catalog, pg_temp and immediately
                // re-read ACL and effective privileges before verification (kanban L15, L43).
                val applyResult = SchemaAclFreshInitializer.applyFreshBootstrapAndReread(
                    connection = jdbc,
                    projection = preGrantAcl,
                    appRole = resolvedAppRole,
                    readOnlyRole = resolvedRoRole,
                )
                applyRemainingBudget()

                requireCoreSchema(jdbc, catalog)
                verifyMigrationPrivileges(applyResult.updatedProjection, resolvedAppRole, resolvedRoRole)
                return@transaction
            }
        }

        check(catalog.hasRelation("schema_version")) {
            "Cannot migrate PostgreSQL schema '${catalog.schema}': schema_version is missing (found $existing)."
        }
        jdbc.createStatement().use { stmt -> stmt.execute("LOCK TABLE $s.schema_version IN ACCESS EXCLUSIVE MODE") }
        applyRemainingBudget()

        val version = readSchemaVersionNumber(jdbc, catalog)
        when (version) {
            PostgresSchemaVersion -> {
                // Verify-only re-entry: no DDL, GRANT, REVOKE or UPDATE.
                // Construct the structural and ACL snapshots strictly after acquiring the exclusive table lock.
                val postLockCatalog = catalog.rereadAfterLockOrInstall(jdbc)
                postLockCatalog.rejectLegacySessions()
                requireCoreSchema(jdbc, postLockCatalog)
                verifyCatalogBackfillParity(jdbc, postLockCatalog)
                val postLockAcl = postLockCatalog.rereadAclProjection(
                    connection = jdbc,
                    requestedRoles = requestedRoles,
                    includeDefaultReaderIfPresent = true,
                )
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

/** Validates the existing core schema without issuing writes. */
public fun requireKodexPostgresSchema(database: PostgresDatabase) {
    database.transaction {
        val jdbc = connection.connection as Connection
        val probe = PostgresSchemaCatalog(jdbc, database.config.schema)
        probe.rejectLegacySessions()
        requireSchemaVersionRow(jdbc, probe)
        val catalog = probe.rereadAfterLockOrInstall(jdbc)
        requireCoreSchema(jdbc, catalog)
        verifyStartupPrivileges(jdbc, catalog)
    }
}

/**
 * Verifies effective (including inherited and `PUBLIC`) privileges for [roleName] in [database]'s
 * target schema strictly by namespace and relation OIDs without modifying PostgreSQL state.
 * Throws [IllegalStateException] if any privilege exceeds or falls short of the read-only SQL contract.
 */
public fun verifyReadOnlySqlRole(
    database: PostgresDatabase,
    roleName: String,
) {
    require(roleName.isNotBlank() && '\u0000' !in roleName) {
        "Read-only SQL role name must not be blank or contain NUL bytes."
    }
    database.transaction {
        val jdbc = connection.connection as Connection
        val catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
        val acl = catalog.rereadAclProjection(
            connection = jdbc,
            requestedRoles = setOf(roleName),
            includeDefaultReaderIfPresent = true,
        )
        val report = SchemaReaderPrivileges.verify(acl, customReadOnlyRole = roleName)
        val closureDifferences = SchemaWriterPrivileges.verifyAclClosure(
            projection = acl,
            writerRoleName = acl.currentUserName,
            customReadOnlyRole = roleName,
            readerClosureMode = ReaderClosureMode.STRICT_WHITELIST,
        )
        check(report.isValid && closureDifferences.isEmpty()) {
            formatReaderDifferences(catalog.schema, report, closureDifferences)
        }
    }
}

private fun managedExistingRelations(catalog: PostgresSchemaCatalog): List<String> =
    (CoreRelations + RetiredTables).filter(catalog::hasRelation)

private fun acquireFreshMigrationLock(connection: Connection, namespaceOid: Long) {
    connection.prepareStatement("SELECT pg_catalog.pg_advisory_xact_lock(?::pg_catalog.int8)").use { stmt ->
        stmt.setLong(1, freshMigrationLockKey(namespaceOid))
        stmt.execute()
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
) {
    catalog.rejectLegacySessions()
    requireSchemaVersionRow(connection, catalog)

    // Continue enforcing cloud-v29-isolation.sql (9-policy closure and 3 historical function hashes)
    // strictly inside the trusted target-first search_path with try/finally restore.
    // cloud-v29-verify.sql is retired from runtime startup checks; its structural, function, and
    // privilege requirements are validated via compareManagedSchema and the ACL matrix.
    catalog.withTrustedSearchPath(connection) {
        connection.createStatement().use { stmt ->
            stmt.execute(resource("cloud-v29-isolation"))
        }
    }

    // Do not filter or suppress Pending* expectations; every unresolved or drifted item must fail explicitly.
    val differences = compareManagedSchema(catalog.requireProjection(), AllRetiredRelations)
    check(differences.isEmpty()) { formatSchemaDifferences(catalog.schema, differences) }

    requireSingletonDataRows(connection, catalog)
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

private fun verifyStartupPrivileges(connection: Connection, catalog: PostgresSchemaCatalog) {
    val acl = catalog.rereadAclProjection(
        connection = connection,
        requestedRoles = emptySet(),
        includeDefaultReaderIfPresent = true,
    )
    val fullReport = SchemaWriterPrivileges.verifyFullMatrix(
        projection = acl,
        writerRoleName = acl.currentUserName,
        customReadOnlyRole = null,
        migrationRoleName = null,
        readerClosureMode = ReaderClosureMode.ALLOW_SAFE_NON_PRIVILEGED_READERS,
    )
    check(fullReport.isValid) { formatAclMatrixDifferences(catalog.schema, fullReport) }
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

private fun formatAclMatrixDifferences(schema: String, report: FullAclMatrixReport): String {
    val diffs = report.allDifferences
    val preview = diffs.take(20).joinToString("; ", transform = ::formatDifference)
    val suffix = if (diffs.size > 20) "; ... (+${diffs.size - 20} more)" else ""
    return "PostgreSQL privilege matrix verification failed on schema '$schema' " +
        "(writer='${report.writerReport.writerRoleName}', ${diffs.size} differences): $preview$suffix"
}
