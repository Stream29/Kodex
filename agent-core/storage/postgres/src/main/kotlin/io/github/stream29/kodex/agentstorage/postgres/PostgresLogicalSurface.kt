package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.Connection
import java.sql.PreparedStatement

/**
 * Transaction isolation / access-mode preamble executed BEFORE the R8 `ACCESS SHARE`
 * `LOCK TABLE` statement so PostgreSQL never rejects `SET TRANSACTION` with `25001`.
 */
public enum class PostgresTransactionIsolation(public val sqlClause: String?) {
    Default(null),
    ReadCommitted("SET TRANSACTION ISOLATION LEVEL READ COMMITTED"),
    ReadCommittedReadOnly("SET TRANSACTION ISOLATION LEVEL READ COMMITTED READ ONLY"),
    RepeatableRead("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"),
    RepeatableReadReadOnly("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"),
    ReadOnly("SET TRANSACTION READ ONLY"),
    ;

    public companion object {
        public fun fromSqlClause(sqlClause: String?): PostgresTransactionIsolation {
            if (sqlClause == null) return Default
            val normalized = sqlClause.trim().replace(Regex("\\s+"), " ").uppercase()
            return when (normalized) {
                "SET TRANSACTION ISOLATION LEVEL READ COMMITTED" -> ReadCommitted
                "SET TRANSACTION ISOLATION LEVEL READ COMMITTED READ ONLY",
                "SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY",
                -> ReadCommittedReadOnly
                "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ" -> RepeatableRead
                "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY",
                "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY",
                -> RepeatableReadReadOnly
                "SET TRANSACTION READ ONLY" -> ReadOnly
                else -> throw IllegalArgumentException("Unsupported SET TRANSACTION clause: '$sqlClause'")
            }
        }
    }
}

/**
 * Active per-transaction R8 schema mode on a checked-out primary connection.
 *
 * - [LogicalL]: `L0` or `L1` transition state; `SET LOCAL search_path` places `<schema>_v24_app`
 *   ahead of `<schema>`, and prepared statements carry the `L` cache identity.
 * - [PhysicalF]: finalized `F` (`0.24.0`) state; `SET LOCAL search_path` uses `<schema>`, and
 *   prepared statements carry the `F` cache identity (disjoint from `L`, preventing `0A000`
 *   cached-plan collisions without disabling server-side prepared statements).
 * - [PurePhysical]: pure-physical path (startup/migrate/capacity/shared-settings/health); does
 *   not switch `search_path` or attach an L/F statement-cache identity.
 */
public enum class PostgresLogicalPhase {
    LogicalL,
    PhysicalF,
    PurePhysical,
}

/** Canonical R8 application logical schema derived from [physicalSchema] (`switch.sql` §1). */
public fun logicalAppSchemaName(physicalSchema: String): String = "${physicalSchema}_v24_app"

/** Canonical R8 read-only SQL logical schema derived from [physicalSchema] (`switch.sql` §1). */
public fun logicalReadOnlySchemaName(physicalSchema: String): String = "${physicalSchema}_v24_ro"

/** Returns the fully-qualified physical relation name `<physicalSchema>.<tableName>`. */
public fun qualifiedPhysicalTable(physicalSchema: String, tableName: String): String =
    "${quotePostgresIdentifier(physicalSchema)}.${quotePostgresIdentifier(tableName)}"

/** Returns the fully-qualified physical `<physicalSchema>."agent_commits"` write target (§5 L39). */
public fun qualifiedPhysicalAgentCommits(physicalSchema: String): String =
    qualifiedPhysicalTable(physicalSchema, "agent_commits")

internal class LogicalStatementTagHandle(
    val physicalSchema: String? = null,
) {
    @Volatile
    var phase: PostgresLogicalPhase = PostgresLogicalPhase.PurePhysical
}

internal interface LogicalPhaseAwareConnection {
    val logicalTagHandle: LogicalStatementTagHandle
}

private val UntaggableSqlPrefixes: Array<String> = arrayOf(
    "/*kodex_mode=",
    "SET ",
    "LOCK ",
    "SAVEPOINT",
    "RELEASE ",
    "ROLLBACK",
    "COMMIT",
    "RESET ",
    "DISCARD ",
    "SHOW ",
    "DEALLOCATE ",
)

/**
 * Separates pgjdbc prepared-statement cache identities between `L` (`/*kodex_mode=L*/ `) and `F`
 * (`/*kodex_mode=F*/ `) while keeping primary-pool server-side prepared statements and
 * `reWriteBatchedInserts=true` active with zero `0A000` replay (§5 L41).
 */
internal fun tagPreparedSqlForPhase(sql: String, phase: PostgresLogicalPhase): String {
    val prefix = when (phase) {
        PostgresLogicalPhase.LogicalL -> "/*kodex_mode=L*/ "
        PostgresLogicalPhase.PhysicalF -> "/*kodex_mode=F*/ "
        PostgresLogicalPhase.PurePhysical -> return sql
    }
    val trimmed = sql.trimStart()
    for (skip in UntaggableSqlPrefixes) {
        if (trimmed.startsWith(skip, ignoreCase = true)) {
            return sql
        }
    }
    return prefix + sql
}

/**
 * Thin `Connection` wrapper for synchronous transactions so prepared statements inherit the
 * active [LogicalStatementTagHandle] without altering Hikari proxy lifecycle semantics.
 */
internal class LogicalTaggedConnection(
    private val delegate: Connection,
    override val logicalTagHandle: LogicalStatementTagHandle,
) : Connection by delegate, LogicalPhaseAwareConnection {
    override fun prepareStatement(sql: String): PreparedStatement =
        delegate.prepareStatement(tagPreparedSqlForPhase(sql, logicalTagHandle.phase))

    override fun prepareStatement(sql: String, resultSetType: Int, resultSetConcurrency: Int): PreparedStatement =
        delegate.prepareStatement(tagPreparedSqlForPhase(sql, logicalTagHandle.phase), resultSetType, resultSetConcurrency)

    override fun prepareStatement(
        sql: String,
        resultSetType: Int,
        resultSetConcurrency: Int,
        resultSetHoldability: Int,
    ): PreparedStatement = delegate.prepareStatement(
        tagPreparedSqlForPhase(sql, logicalTagHandle.phase),
        resultSetType,
        resultSetConcurrency,
        resultSetHoldability,
    )

    override fun prepareStatement(sql: String, autoGeneratedKeys: Int): PreparedStatement =
        delegate.prepareStatement(tagPreparedSqlForPhase(sql, logicalTagHandle.phase), autoGeneratedKeys)

    override fun prepareStatement(sql: String, columnIndexes: IntArray?): PreparedStatement =
        delegate.prepareStatement(tagPreparedSqlForPhase(sql, logicalTagHandle.phase), columnIndexes)

    override fun prepareStatement(sql: String, columnNames: Array<out String>?): PreparedStatement =
        delegate.prepareStatement(tagPreparedSqlForPhase(sql, logicalTagHandle.phase), columnNames)
}

/** Returns the active [PostgresLogicalPhase] bound to [this] connection, or [PostgresLogicalPhase.PurePhysical]. */
public fun Connection.activeLogicalPhase(): PostgresLogicalPhase =
    (this as? LogicalPhaseAwareConnection)?.logicalTagHandle?.phase ?: PostgresLogicalPhase.PurePhysical

/** Returns the physical schema name bound to [this] connection, or `null` if unwrapped. */
public fun Connection.boundPhysicalSchemaOrNull(): String? =
    (this as? LogicalPhaseAwareConnection)?.logicalTagHandle?.physicalSchema

/** Returns the bound physical schema name, or [fallback] when non-null, else fails closed. */
public fun Connection.requirePhysicalSchema(fallback: String? = null): String =
    boundPhysicalSchemaOrNull()
        ?: fallback
        ?: error("Physical PostgreSQL schema is not bound to this JDBC connection.")

/**
 * Returns the expected `pg_catalog.current_schema()` identity for [this] connection:
 * `<physicalSchema>_v24_app` inside a signed `L` transaction, or [physicalSchema] otherwise.
 */
public fun Connection.expectedCurrentSchema(physicalSchema: String): String =
    when (activeLogicalPhase()) {
        PostgresLogicalPhase.LogicalL -> logicalAppSchemaName(physicalSchema)
        PostgresLogicalPhase.PhysicalF, PostgresLogicalPhase.PurePhysical -> physicalSchema
    }

internal fun Connection.enterPrimaryLogicalTransactionSurface(
    physicalSchema: String,
    isolation: PostgresTransactionIsolation,
    expectedFinalVersion: Triple<Int, Int, Int>? = null,
): PostgresLogicalPhase {
    val existing = activeLogicalPhase()
    if (existing != PostgresLogicalPhase.PurePhysical) {
        return existing
    }
    val physIdent = quotePostgresIdentifier(physicalSchema)
    val appSchema = logicalAppSchemaName(physicalSchema)
    val roSchema = logicalReadOnlySchemaName(physicalSchema)
    createStatement().use { stmt ->
        isolation.sqlClause?.let(stmt::execute)
        // Acquire ACCESS SHARE on physical schema_version BEFORE the transaction's first snapshot
        // so Contract (clean.sql, which holds ACCESS EXCLUSIVE on schema_version) cannot race L->F.
        stmt.execute("LOCK TABLE $physIdent.schema_version IN ACCESS SHARE MODE")
    }
    val phase = probeSignedPrimaryPhaseAfterLock(
        physicalSchema = physicalSchema,
        appSchema = appSchema,
        roSchema = roSchema,
        expectedFinalVersion = expectedFinalVersion,
    )
    val searchPathSql = when (phase) {
        PostgresLogicalPhase.LogicalL ->
            "SET LOCAL search_path TO ${quotePostgresIdentifier(appSchema)}, $physIdent, pg_catalog, pg_temp"
        PostgresLogicalPhase.PhysicalF ->
            "SET LOCAL search_path TO $physIdent, pg_catalog, pg_temp"
        PostgresLogicalPhase.PurePhysical ->
            error("Unexpected PurePhysical phase returned by primary logical probe.")
    }
    createStatement().use { stmt -> stmt.execute(searchPathSql) }
    (this as? LogicalPhaseAwareConnection)?.logicalTagHandle?.phase = phase
    return phase
}

private fun Connection.probeSignedPrimaryPhaseAfterLock(
    physicalSchema: String,
    appSchema: String,
    roSchema: String,
    expectedFinalVersion: Triple<Int, Int, Int>?,
): PostgresLogicalPhase {
    val physIdent = quotePostgresIdentifier(physicalSchema)
    val sql =
        """
        SELECT
            (SELECT n.oid FROM pg_catalog.pg_namespace n WHERE n.nspname = ?) AS phys_ns,
            (SELECT n.oid FROM pg_catalog.pg_namespace n WHERE n.nspname = ?) AS app_ns,
            (SELECT n.oid FROM pg_catalog.pg_namespace n WHERE n.nspname = ?) AS ro_ns,
            EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = ? AND c.relname = 'kodex_v24_commit_patch' AND c.relkind = 'r'
            ) AS has_patch_table,
            EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = ? AND c.relname = 'agent_commits' AND c.relkind = 'v'
            ) AS has_app_commits_view,
            EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = ? AND c.relname = 'agent_timeline_preview_view' AND c.relkind = 'v'
            ) AS has_app_preview_view,
            EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = ? AND c.relname = 'agent_commits' AND c.relkind = 'v'
            ) AS has_ro_commits_view,
            EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = ? AND c.relname = 'agent_timeline_preview_view' AND c.relkind = 'v'
            ) AS has_ro_preview_view,
            (SELECT pg_catalog.string_agg(a.attname, ',' ORDER BY a.attname)
             FROM pg_catalog.pg_attribute a
             JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
             JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname = ? AND c.relname = 'schema_version'
               AND a.attnum > 0 AND NOT a.attisdropped) AS sv_cols,
            (SELECT pg_catalog.jsonb_agg(pg_catalog.to_jsonb(sv))::pg_catalog.text
             FROM $physIdent.schema_version sv) AS sv_rows_json
        """.trimIndent()
    return prepareStatement(sql).use { stmt ->
        stmt.setString(1, physicalSchema)
        stmt.setString(2, appSchema)
        stmt.setString(3, roSchema)
        stmt.setString(4, physicalSchema)
        stmt.setString(5, appSchema)
        stmt.setString(6, appSchema)
        stmt.setString(7, roSchema)
        stmt.setString(8, roSchema)
        stmt.setString(9, physicalSchema)
        stmt.executeQuery().use { rs ->
            check(rs.next()) {
                "Primary R8 phase probe returned no row for schema '$physicalSchema'."
            }
            rs.getLong(1)
            check(!rs.wasNull()) { "Physical schema '$physicalSchema' does not exist." }
            rs.getLong(2)
            val hasAppNs = !rs.wasNull()
            rs.getLong(3)
            val hasRoNs = !rs.wasNull()
            val hasPatchTable = rs.getBoolean(4)
            val hasAppCommitsView = rs.getBoolean(5)
            val hasAppPreviewView = rs.getBoolean(6)
            val hasRoCommitsView = rs.getBoolean(7)
            val hasRoPreviewView = rs.getBoolean(8)
            val svCols = rs.getString(9).orEmpty()
            val svRowsJson = rs.getString(10)
            classifySignedPrimaryPhase(
                physicalSchema = physicalSchema,
                hasAppNs = hasAppNs,
                hasRoNs = hasRoNs,
                hasPatchTable = hasPatchTable,
                hasAppCommitsView = hasAppCommitsView,
                hasAppPreviewView = hasAppPreviewView,
                hasRoCommitsView = hasRoCommitsView,
                hasRoPreviewView = hasRoPreviewView,
                svCols = svCols,
                svRowsJson = svRowsJson,
                expectedFinalVersion = expectedFinalVersion,
            )
        }
    }
}

private fun classifySignedPrimaryPhase(
    physicalSchema: String,
    hasAppNs: Boolean,
    hasRoNs: Boolean,
    hasPatchTable: Boolean,
    hasAppCommitsView: Boolean,
    hasAppPreviewView: Boolean,
    hasRoCommitsView: Boolean,
    hasRoPreviewView: Boolean,
    svCols: String,
    svRowsJson: String?,
    expectedFinalVersion: Triple<Int, Int, Int>?,
): PostgresLogicalPhase {
    val rows = svRowsJson?.let { Json.parseToJsonElement(it).jsonArray }
    check(rows != null && rows.size == 1) {
        "Refusing transaction on '$physicalSchema': schema_version must contain exactly 1 row (found ${rows?.size ?: 0})."
    }
    val row = rows[0].jsonObject
    val singleton = (row["singleton"] as? JsonPrimitive)?.booleanOrNull == true
    check(singleton) {
        "Refusing transaction on '$physicalSchema': schema_version.singleton must be true."
    }

    val allR8Present = hasAppNs && hasRoNs && hasPatchTable &&
        hasAppCommitsView && hasAppPreviewView && hasRoCommitsView && hasRoPreviewView
    val allR8Absent = !hasAppNs && !hasRoNs && !hasPatchTable &&
        !hasAppCommitsView && !hasAppPreviewView && !hasRoCommitsView && !hasRoPreviewView

    return when (svCols) {
        "singleton,version" -> {
            val legacyVersion = (row["version"] as? JsonPrimitive)?.intOrNull
            check(legacyVersion == 33 && allR8Present) {
                "Refusing transaction on '$physicalSchema': legacy schema_version=$legacyVersion requires " +
                    "complete R8 logical surface (appNs=$hasAppNs, roNs=$hasRoNs, patch=$hasPatchTable, " +
                    "appViews=$hasAppCommitsView/$hasAppPreviewView, roViews=$hasRoCommitsView/$hasRoPreviewView)."
            }
            PostgresLogicalPhase.LogicalL
        }
        "maintenance,major,minor,patch,singleton" -> {
            val maintenance = (row["maintenance"] as? JsonPrimitive)?.booleanOrNull
            val major = (row["major"] as? JsonPrimitive)?.intOrNull
            val minor = (row["minor"] as? JsonPrimitive)?.intOrNull
            val patch = (row["patch"] as? JsonPrimitive)?.intOrNull
            check(
                maintenance == false &&
                    major != null && major >= 0 &&
                    minor != null && minor >= 0 &&
                    patch != null && patch >= 0 &&
                    allR8Absent,
            ) {
                "Refusing transaction on '$physicalSchema': final schema_version($major.$minor.$patch, " +
                    "maintenance=$maintenance) requires zero R8 leftovers " +
                    "(appNs=$hasAppNs, roNs=$hasRoNs, patch=$hasPatchTable)."
            }
            if (expectedFinalVersion != null) {
                check(Triple(major, minor, patch) == expectedFinalVersion) {
                    "Refusing transaction on '$physicalSchema': observed schema_version " +
                        "$major.$minor.$patch does not match expected " +
                        "${expectedFinalVersion.first}.${expectedFinalVersion.second}.${expectedFinalVersion.third}."
                }
            }
            PostgresLogicalPhase.PhysicalF
        }
        else -> error(
            "Refusing transaction on '$physicalSchema': unrecognized schema_version column layout '$svCols'.",
        )
    }
}
