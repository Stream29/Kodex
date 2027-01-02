package io.github.stream29.kodex.agentstorage.postgres

import com.zaxxer.hikari.HikariDataSource
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.contract.AgentSqlColumn
import io.github.stream29.kodex.agentstorage.contract.AgentSqlDiagnostic
import io.github.stream29.kodex.agentstorage.contract.AgentSqlError
import io.github.stream29.kodex.agentstorage.contract.AgentSqlExample
import io.github.stream29.kodex.agentstorage.contract.AgentSqlInputBytes
import io.github.stream29.kodex.agentstorage.contract.AgentSqlQueryResult
import io.github.stream29.kodex.agentstorage.contract.AgentSqlRelation
import io.github.stream29.kodex.agentstorage.contract.AgentSqlResultBytes
import io.github.stream29.kodex.agentstorage.contract.AgentSqlResultJson
import io.github.stream29.kodex.agentstorage.contract.AgentSqlResultRows
import io.github.stream29.kodex.agentstorage.contract.AgentSqlSchemaOutcome
import io.github.stream29.kodex.agentstorage.contract.AgentSqlSchemaResult
import io.github.stream29.kodex.auth.TransitionLR8ViewKind
import io.github.stream29.kodex.auth.verifyTransitionLR8ViewDefinition
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.postgresql.core.Parser
import org.postgresql.util.PSQLException
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Statement
import java.sql.Types
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

public const val PostgresAgentSqlDeadlineMillis: Long = 1000L
public const val PostgresAgentSqlLockTimeoutMillis: Long = 250L
public const val PostgresAgentSqlIdleInTransactionTimeoutMillis: Long = 2000L
public const val PostgresAgentSqlFetchSize: Int = 100
public const val PostgresAgentSqlMaxConcurrentQueries: Int = 8

private class SqlRejection(val code: AgentSqlError, override val message: String) : RuntimeException(message)

private val MandatoryPrivateRelations: Set<String> = CorePrivateTables + setOf(
    "schedules",
    "schema_version",
    "projection_lane",
    "projection_change",
    "kodex_v24_commit_patch",
    "kodex_v24_progress",
)

private val PublicReadOnlyRelationNames: Set<String> = setOf(
    "agents",
    "agent_commits",
    "acp_client_configs",
    "session_catalog_view",
    "agent_timeline_preview_view",
)

private data class VerifiedReadOnlySurface(
    val phase: PostgresLogicalPhase,
    val publicRelationOids: Array<Long>,
)

private data class ReadOnlyLogicalViewDefs(
    val commitsDef: String,
    val previewDef: String,
    val physSqlIdent: String,
    val roSqlIdent: String,
)

/** Both query and discovery use only the dedicated read-only pool. */
public class PostgresAgentSql(
    private val database: PostgresDatabase,
    managedPrivateTables: Set<String>,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    private val deadlineMillis: Long = PostgresAgentSqlDeadlineMillis,
    private val maxInputBytes: Int = AgentSqlInputBytes,
    maxCellBytes: Int = AgentSqlResultBytes,
    private val maxResultBytes: Int = AgentSqlResultBytes,
    private val maxResultRows: Int = AgentSqlResultRows,
    private val fetchSize: Int = PostgresAgentSqlFetchSize,
) {
    private val privateRelations = (managedPrivateTables + MandatoryPrivateRelations).toTypedArray()
    private val effectiveMaxCellBytes: Int = minOf(maxCellBytes, maxResultBytes)

    init {
        require(deadlineMillis > 0 && maxInputBytes > 0 && maxCellBytes > 0 && maxResultBytes > 0)
        require(maxResultRows in 1..AgentSqlResultRows && fetchSize > 0)
    }

    public suspend fun schema(): AgentSqlSchemaOutcome {
        val started = TimeSource.Monotonic.markNow()
        return try {
            val result = executeReadOnly(started, emptySet()) { conn, active, surface ->
                val oidArray = conn.createArrayOf("oid", surface.publicRelationOids)
                try {
                    conn.prepareStatement(CatalogByOidsSql).use { stmt ->
                        active.set(stmt)
                        currentCoroutineContext().ensureActive()
                        stmt.fetchSize = fetchSize
                        stmt.setArray(1, oidArray)
                        stmt.executeQuery().use { rs -> schemaFromCatalog(rs, privateRelations) }
                    }
                } finally {
                    runCatching { oidArray.free() }
                }
            }
            AgentSqlSchemaOutcome.Success(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AgentSqlSchemaOutcome.Failure(failureResult(started, error))
        }
    }

    public suspend fun query(sql: String): AgentSqlQueryResult {
        val started = TimeSource.Monotonic.markNow()
        return try {
            if (sql.length > maxInputBytes || sql.encodeToByteArray().size > maxInputBytes || '\u0000' in sql) {
                throw SqlRejection(AgentSqlError.INVALID_INPUT, "Expected UTF-8 SQL up to $maxInputBytes bytes without NUL.")
            }
            val calls = inspectStatement(sql)
            executeReadOnly(started, calls) { conn, active, _ ->
                conn.createStatement().use { statement ->
                    active.set(statement)
                    currentCoroutineContext().ensureActive()
                    statement.fetchSize = fetchSize
                    statement.setEscapeProcessing(false)
                    if (!statement.execute(sql)) invalidStatement()
                    statement.resultSet.use { readResultSet(it, started) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failureResult(started, error)
        }
    }

    private fun failureResult(started: TimeMark, error: Exception): AgentSqlQueryResult = AgentSqlQueryResult(
        elapsedMillis = started.elapsedNow().inWholeMilliseconds,
        error = if (error is SqlRejection) AgentSqlDiagnostic(error.code, error.message)
        else postgresAgentSqlDiagnostic(error, database.secrets),
    )

    private suspend fun <T : Any> executeReadOnly(
        started: TimeMark,
        calls: Set<String>,
        run: suspend (Connection, AtomicReference<Statement?>, VerifiedReadOnlySurface) -> T,
    ): T = withContext(Dispatchers.Default) {
        val pool = database.readOnlyDataSource ?: throw SqlRejection(
            AgentSqlError.UNAVAILABLE, "The read-only PostgreSQL pool (kodex_sql_ro) is not configured.",
        )
        val deadline = started + deadlineMillis.milliseconds
        val physicalSchema = database.config.schema
        val roSchema = logicalReadOnlySchemaName(physicalSchema)
        val appSchema = logicalAppSchemaName(physicalSchema)
        val physIdent = quotePostgresIdentifier(physicalSchema)
        val roIdent = quotePostgresIdentifier(roSchema)
        // Keep the wall-clock watchdog independent of the caller's clock and the bounded JDBC pool.
        withTimeoutOrNull(-deadline.elapsedNow()) {
            supervisorScope {
                val active = AtomicReference<Statement?>()
                val worker = async(dispatcher) {
                    withConnection(pool) { conn ->
                        val caller = try {
                            originalAgentCaller()
                        } catch (_: IllegalStateException) {
                            denied()
                        }
                        val scope = when (reviewAgentAccess(caller, AgentAction.Sql)) {
                            AgentScope.None -> denied()
                            AgentScope.Self -> "Self"
                            AgentScope.Tenant -> "Tenant"
                        }
                        val remaining = (-deadline.elapsedNow()).inWholeMilliseconds
                        if (remaining <= 0) deadlineExceeded()
                        conn.createStatement().use { setup ->
                            active.set(setup)
                            setup.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
                            setup.execute("SET LOCAL statement_timeout = '${remaining}ms'")
                            setup.execute("SET LOCAL lock_timeout = '${PostgresAgentSqlLockTimeoutMillis}ms'")
                            setup.execute("SET LOCAL idle_in_transaction_session_timeout = '${PostgresAgentSqlIdleInTransactionTimeoutMillis}ms'")
                            // Acquire ACCESS SHARE on physical agents BEFORE first snapshot (RO is never granted schema_version).
                            setup.execute("LOCK TABLE $physIdent.agents IN ACCESS SHARE MODE")
                        }
                        val phase = probeReadOnlyLogicalPhase(
                            conn = conn,
                            active = active,
                            physicalSchema = physicalSchema,
                            appSchema = appSchema,
                            roSchema = roSchema,
                        )
                        conn.createStatement().use { sp ->
                            active.set(sp)
                            when (phase) {
                                PostgresLogicalPhase.LogicalL ->
                                    sp.execute("SET LOCAL search_path TO $roIdent, $physIdent, pg_catalog, pg_temp")
                                PostgresLogicalPhase.PhysicalF ->
                                    sp.execute("SET LOCAL search_path TO $physIdent, pg_catalog, pg_temp")
                                PostgresLogicalPhase.PurePhysical -> denied()
                            }
                        }
                        conn.prepareStatement(BindReadOnlySql).use { bind ->
                            active.set(bind)
                            currentCoroutineContext().ensureActive()
                            bind.setString(1, caller.tenantId.value)
                            bind.setString(2, caller.userId.value)
                            bind.setString(3, caller.role.name.lowercase())
                            bind.setString(4, scope)
                            bind.execute()
                        }
                        val surface = verifyReadOnlySurface(
                            conn = conn,
                            active = active,
                            phase = phase,
                            username = pool.username,
                            calls = calls,
                            physicalSchema = physicalSchema,
                            roSchema = roSchema,
                            physIdent = physIdent,
                            roIdent = roIdent,
                        )
                        run(conn, active, surface)
                    }
                }
                try {
                    worker.await()
                } catch (cancelled: CancellationException) {
                    active.getAndSet(null)?.let { statement ->
                        withContext(NonCancellable + Dispatchers.IO) {
                            cleanup("cancel statement") { statement.cancel() }
                        }
                    }
                    throw cancelled
                }
            }
        } ?: deadlineExceeded()
    }

    private suspend fun probeReadOnlyLogicalPhase(
        conn: Connection,
        active: AtomicReference<Statement?>,
        physicalSchema: String,
        appSchema: String,
        roSchema: String,
    ): PostgresLogicalPhase = conn.prepareStatement(ProbeReadOnlyPhaseSql).use { probe ->
        active.set(probe)
        currentCoroutineContext().ensureActive()
        probe.setString(1, physicalSchema)
        probe.setString(2, appSchema)
        probe.setString(3, roSchema)
        probe.setString(4, roSchema)
        probe.setString(5, roSchema)
        probe.setString(6, roSchema)
        probe.setString(7, roSchema)
        probe.setString(8, roSchema)
        probe.setString(9, physicalSchema)
        probe.executeQuery().use { rs ->
            if (!rs.next()) denied()
            rs.getLong(1)
            if (rs.wasNull()) denied()
            rs.getLong(2)
            val hasAppNs = !rs.wasNull()
            rs.getLong(3)
            val hasRoNs = !rs.wasNull()
            val hasRoCommits = rs.getBoolean(4)
            val hasRoPreview = rs.getBoolean(5)
            val hasRoPosFn = rs.getBoolean(6)
            val hasRoFrontierFn = rs.getBoolean(7)
            val hasRoMismatchFn = rs.getBoolean(8)
            val hasPatchTable = rs.getBoolean(9)
            val allLogical = hasAppNs && hasRoNs && hasRoCommits && hasRoPreview &&
                hasRoPosFn && hasRoFrontierFn && hasRoMismatchFn && hasPatchTable
            val allPhysical = !hasAppNs && !hasRoNs && !hasRoCommits && !hasRoPreview &&
                !hasRoPosFn && !hasRoFrontierFn && !hasRoMismatchFn && !hasPatchTable
            when {
                allLogical -> PostgresLogicalPhase.LogicalL
                allPhysical -> PostgresLogicalPhase.PhysicalF
                else -> denied()
            }
        }
    }

    private suspend fun verifyReadOnlySurface(
        conn: Connection,
        active: AtomicReference<Statement?>,
        phase: PostgresLogicalPhase,
        username: String,
        calls: Set<String>,
        physicalSchema: String,
        roSchema: String,
        physIdent: String,
        roIdent: String,
    ): VerifiedReadOnlySurface {
        val callsArray = conn.createArrayOf("text", calls.toTypedArray())
        val privateArray = conn.createArrayOf("text", privateRelations)
        try {
            val sql = when (phase) {
                PostgresLogicalPhase.LogicalL -> CheckReadOnlyLogicalSql
                PostgresLogicalPhase.PhysicalF -> CheckReadOnlyPhysicalSql
                PostgresLogicalPhase.PurePhysical -> denied()
            }
            val oids = conn.prepareStatement(sql).use { guard ->
                active.set(guard)
                currentCoroutineContext().ensureActive()
                when (phase) {
                    PostgresLogicalPhase.LogicalL -> {
                        guard.setString(1, physicalSchema)
                        guard.setString(2, roSchema)
                        guard.setString(3, username)
                        guard.setArray(4, callsArray)
                        guard.setArray(5, privateArray)
                    }
                    PostgresLogicalPhase.PhysicalF -> {
                        guard.setString(1, physicalSchema)
                        guard.setString(2, username)
                        guard.setArray(3, callsArray)
                        guard.setArray(4, privateArray)
                    }
                    PostgresLogicalPhase.PurePhysical -> denied()
                }
                guard.executeQuery().use { rs ->
                    if (!rs.next() || !rs.getBoolean(1)) denied()
                    val collected = Array(5) { idx ->
                        val oid = rs.getLong(idx + 2)
                        if (rs.wasNull() || oid <= 0L) denied()
                        oid
                    }
                    if (collected.toSet().size != 5) denied()
                    collected
                }
            }
            if (phase == PostgresLogicalPhase.LogicalL) {
                verifyReadOnlyLogicalViewDefinitions(
                    conn = conn,
                    active = active,
                    commitsOid = oids[3],
                    previewOid = oids[4],
                    physicalSchema = physicalSchema,
                    roSchema = roSchema,
                    physIdent = physIdent,
                    roIdent = roIdent,
                )
            }
            return VerifiedReadOnlySurface(phase = phase, publicRelationOids = oids)
        } finally {
            runCatching { callsArray.free() }
            runCatching { privateArray.free() }
        }
    }

    private suspend fun verifyReadOnlyLogicalViewDefinitions(
        conn: Connection,
        active: AtomicReference<Statement?>,
        commitsOid: Long,
        previewOid: Long,
        physicalSchema: String,
        roSchema: String,
        physIdent: String,
        roIdent: String,
    ) {
        conn.createStatement().use { sp ->
            active.set(sp)
            currentCoroutineContext().ensureActive()
            sp.execute("SET LOCAL search_path TO pg_catalog, pg_temp")
        }
        val snapshot = conn.prepareStatement(ReadOnlyLogicalViewDefsSql).use { stmt ->
            active.set(stmt)
            currentCoroutineContext().ensureActive()
            stmt.setLong(1, commitsOid)
            stmt.setLong(2, previewOid)
            stmt.setString(3, physicalSchema)
            stmt.setString(4, roSchema)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) denied()
                ReadOnlyLogicalViewDefs(
                    commitsDef = rs.getString(1) ?: denied(),
                    previewDef = rs.getString(2) ?: denied(),
                    physSqlIdent = rs.getString(3) ?: denied(),
                    roSqlIdent = rs.getString(4) ?: denied(),
                )
            }
        }
        conn.createStatement().use { sp ->
            active.set(sp)
            currentCoroutineContext().ensureActive()
            sp.execute("SET LOCAL search_path TO $roIdent, $physIdent, pg_catalog, pg_temp")
        }
        try {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.RoCommits,
                snapshot.commitsDef,
                snapshot.physSqlIdent,
                snapshot.roSqlIdent,
            )
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.RoPreview,
                snapshot.previewDef,
                snapshot.physSqlIdent,
                snapshot.roSqlIdent,
            )
        } catch (_: IllegalStateException) {
            denied()
        }
    }

    private suspend fun <T> withConnection(pool: HikariDataSource, block: suspend (Connection) -> T): T {
        var acquired: Connection? = null
        var evict = false
        try {
            // Hikari's checkout is interruptible. Retain ownership even if cancellation wins on return.
            try {
                runInterruptible { acquired = pool.connection }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Hikari wraps the interrupt from runInterruptible in SQLException.
                // Let the query deadline (or its caller) own the cancellation outcome.
                currentCoroutineContext().ensureActive()
                val diagnostic = postgresAgentSqlDiagnostic(error, database.secrets, acquiringConnection = true)
                throw SqlRejection(diagnostic.code, diagnostic.message)
            }
            val conn = checkNotNull(acquired)
            currentCoroutineContext().ensureActive()
            conn.autoCommit = false
            return block(conn)
        } catch (error: Throwable) {
            val kind = classifyPostgresSqlState(findSqlException(error)?.sqlState)
            evict = error is CancellationException || kind == PostgresErrorKind.QueryCanceled ||
                kind == PostgresErrorKind.ConnectionException || error.suppressed.isNotEmpty()
            throw error
        } finally {
            acquired?.let { conn ->
                if (evict || !currentCoroutineContext().isActive || !cleanup("roll back transaction") { if (!conn.isClosed) conn.rollback() }) {
                    cleanup("evict connection") { if (!conn.isClosed) pool.evictConnection(conn) }
                }
                cleanup("close connection") { conn.close() }
            }
        }
    }

    private inline fun cleanup(operation: String, block: () -> Unit): Boolean =
        runCatching(block).onFailure {
            AgentSqlLogger.warn { "PostgreSQL agent SQL could not $operation: ${postgresAgentSqlDiagnostic(it, database.secrets).message}" }
        }.isSuccess

    private fun readResultSet(rs: ResultSet, started: TimeMark): AgentSqlQueryResult {
        val meta = rs.metaData
        val columns = (1..meta.columnCount).map { meta.getColumnLabel(it) }
        val timestamps = BooleanArray(columns.size) {
            meta.getColumnType(it + 1) == Types.TIMESTAMP_WITH_TIMEZONE || meta.getColumnTypeName(it + 1) == "timestamptz"
        }
        val framing = AgentSqlResultJson.encodeToString(
            AgentSqlQueryResult.serializer(),
            AgentSqlQueryResult(deadlineMillis, columns, emptyList(), false),
        ).encodeToByteArray().size
        if (framing > maxResultBytes) tooLarge()
        val rows = ArrayList<List<JsonElement>>()
        var encoded = framing
        var truncated = false
        while (rs.next()) {
            if (started.elapsedNow() >= deadlineMillis.milliseconds) deadlineExceeded()
            if (rows.size == maxResultRows) {
                truncated = true
                break
            }
            var rowSize = 2
            val row = List(columns.size) { index ->
                val cell = decodeCell(rs, index + 1, timestamps[index])
                rowSize += AgentSqlResultJson.encodeToString(JsonElement.serializer(), cell).encodeToByteArray().size
                if (index > 0) ++rowSize
                if (rowSize > maxResultBytes - framing) tooLarge()
                cell
            }
            encoded += rowSize + if (rows.isEmpty()) 0 else 1
            if (encoded > maxResultBytes) {
                truncated = true
                break
            }
            rows.add(row)
        }
        return AgentSqlQueryResult(started.elapsedNow().inWholeMilliseconds, columns, rows, truncated)
    }

    private fun decodeCell(rs: ResultSet, col: Int, timestamp: Boolean): JsonElement {
        val raw = if (timestamp) rs.getObject(col, OffsetDateTime::class.java)?.toInstant() else rs.getObject(col)
        fun tagged(type: String, key: String, value: String) = buildJsonObject {
            put("type", type)
            put(key, value)
        }
        fun real(d: Double) = if (d.isFinite()) JsonPrimitive(d)
            else tagged("real", "value", if (d > 0) "+infinity" else if (d < 0) "-infinity" else "nan")
        return when (raw) {
            null -> JsonNull
            is Boolean -> JsonPrimitive(raw)
            is Byte, is Short, is Int, is Long, is BigInteger -> tagged("integer", "value", raw.toString())
            is BigDecimal -> if (raw.scale() > 0) real(raw.toDouble()) else tagged("integer", "value", raw.toBigInteger().toString())
            is Float -> real(raw.toDouble())
            is Double -> real(raw)
            is ByteArray -> {
                if (raw.size > effectiveMaxCellBytes) tooLarge()
                tagged("blob", "base64", Base64.Default.encode(raw))
            }
            else -> {
                val text = raw.toString()
                if (text.length > effectiveMaxCellBytes || text.encodeToByteArray().size > effectiveMaxCellBytes) tooLarge()
                JsonPrimitive(text)
            }
        }
    }
}

private val AgentSqlLogger = KotlinLogging.logger {}

internal fun postgresAgentSqlDiagnostic(
    error: Throwable,
    secrets: Collection<String>,
    acquiringConnection: Boolean = false,
): AgentSqlDiagnostic {
    val mapped = mapPostgresException(error, secrets)
    val sqlException = findSqlException(error)
    val sqlState = mapped.sqlState
    val (code, context) = when {
        acquiringConnection || mapped.kind == PostgresErrorKind.ConnectionException ->
            AgentSqlError.UNAVAILABLE to "The read-only PostgreSQL database is unavailable"
        mapped.kind == PostgresErrorKind.InsufficientPrivilege || mapped.kind == PostgresErrorKind.ReadOnlySqlTransaction ->
            AgentSqlError.DENIED to "The query is outside the public read-only model"
        mapped.kind == PostgresErrorKind.QueryCanceled ->
            AgentSqlError.TIMEOUT to "PostgreSQL cancelled the query"
        mapped.kind == PostgresErrorKind.LockNotAvailable ->
            AgentSqlError.TIMEOUT to "A PostgreSQL lock was not available"
        sqlState == "42601" ->
            AgentSqlError.INVALID_INPUT to "Invalid PostgreSQL syntax"
        else ->
            AgentSqlError.QUERY_FAILED to "PostgreSQL did not complete the query"
    }
    val position = (sqlException as? PSQLException)?.serverErrorMessage?.position
    val seen = HashSet<Throwable>()
    val reasons = linkedSetOf<String>()
    fun addReasons(first: Throwable?) {
        var current = first
        while (current != null && seen.add(current)) {
            val reason = current.message?.takeIf(String::isNotBlank)
            val type = current.javaClass
            reasons += if (current is PSQLException && reason != null) reason
            else "${type.simpleName.ifEmpty { type.name }}${reason?.let { ": $it" }.orEmpty()}"
            current = current.cause
        }
    }
    addReasons(error)
    addReasons(sqlException)
    val message = buildString {
        append(context)
        if (sqlState != null) append(" (SQLSTATE ").append(sqlState).append(')')
        if (position != null && position > 0 && reasons.none { "Position: $position" in it }) {
            append(" at position ").append(position)
        }
        append(": ").append(redactSecrets(reasons.joinToString("\nCaused by: "), secrets))
    }
    return AgentSqlDiagnostic(code, message)
}

private fun deadlineExceeded(): Nothing = throw SqlRejection(AgentSqlError.TIMEOUT, "Query deadline exceeded.")
private fun denied(): Nothing = throw SqlRejection(AgentSqlError.DENIED, "Outside the public read-only SQL model.")
private fun invalidStatement(): Nothing = throw SqlRejection(AgentSqlError.INVALID_INPUT, "Pass one valid read-only SQL statement.")
private fun tooLarge(): Nothing = throw SqlRejection(AgentSqlError.VALUE_TOO_LARGE, "A cell or row exceeds the result allowance.")

// set_config(..., true) is SET LOCAL with parameters, not identity literals in pg_stat_activity.
private const val BindReadOnlySql = """
    SELECT pg_catalog.set_config('kodex.current_tenant_id', ?, true),
           pg_catalog.set_config('kodex.current_user_id', ?, true),
           pg_catalog.set_config('kodex.current_tenant_role', ?, true),
           pg_catalog.set_config('kodex.agent_sql_scope', ?, true),
           pg_catalog.set_config('kodex.agent_sql_nonce', pg_catalog.gen_random_uuid()::text, true)
"""

// Runs right after LOCK TABLE <physical>.agents IN ACCESS SHARE MODE; determines signed L vs F
// solely from pg_catalog metadata without touching schema_version (which RO is never granted).
private const val ProbeReadOnlyPhaseSql = """
    SELECT
        (SELECT n.oid FROM pg_catalog.pg_namespace n WHERE n.nspname = ?) AS phys_ns,
        (SELECT n.oid FROM pg_catalog.pg_namespace n WHERE n.nspname = ?) AS app_ns,
        (SELECT n.oid FROM pg_catalog.pg_namespace n WHERE n.nspname = ?) AS ro_ns,
        EXISTS (
            SELECT 1 FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = ? AND c.relname = 'agent_commits' AND c.relkind = 'v'
        ) AS has_ro_commits,
        EXISTS (
            SELECT 1 FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = ? AND c.relname = 'agent_timeline_preview_view' AND c.relkind = 'v'
        ) AS has_ro_preview,
        EXISTS (
            SELECT 1 FROM pg_catalog.pg_proc p
            JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
            WHERE n.nspname = ? AND p.proname = 'agent_history_position'
              AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint'
        ) AS has_ro_pos_fn,
        EXISTS (
            SELECT 1 FROM pg_catalog.pg_proc p
            JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
            WHERE n.nspname = ? AND p.proname = 'agent_history_frontier'
              AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint'
        ) AS has_ro_frontier_fn,
        EXISTS (
            SELECT 1 FROM pg_catalog.pg_proc p
            JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
            WHERE n.nspname = ? AND p.proname = 'kodex_v24_patch_mismatch'
              AND pg_catalog.oidvectortypes(p.proargtypes) = ''
        ) AS has_ro_mismatch_fn,
        EXISTS (
            SELECT 1 FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = ? AND c.relname = 'kodex_v24_commit_patch' AND c.relkind = 'r'
        ) AS has_patch_table
"""

private const val ExpectedNineRlsPoliciesSql = """
    (
        SELECT pg_catalog.count(*) = 4
           AND pg_catalog.bool_and(
               c.relkind = 'r'
               AND c.relrowsecurity
               AND c.relforcerowsecurity
               AND pg_catalog.row_security_active(c.oid)
               AND NOT pg_catalog.has_table_privilege(c.oid, 'INSERT')
           )
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ns.phys_oid
          AND c.relname IN ('agents', 'agent_commits', 'schedules', 'acp_client_configs')
    )
    AND (
        SELECT pg_catalog.count(*) = 9
           AND pg_catalog.count(*) FILTER (
               WHERE (c.relname = 'agents' AND pol.polname IN ('agents_access', 'agents_tenant_read'))
                  OR (c.relname = 'agent_commits' AND pol.polname IN ('agent_commits_access', 'agent_commits_private_payload', 'agent_commits_tenant_read'))
                  OR (c.relname = 'schedules' AND pol.polname IN ('schedules_access', 'schedules_tenant_read'))
                  OR (c.relname = 'acp_client_configs' AND pol.polname IN ('acp_client_configs_access', 'acp_client_configs_tenant_read'))
           ) = 9
        FROM pg_catalog.pg_policy pol
        JOIN pg_catalog.pg_class c ON c.oid = pol.polrelid
        WHERE c.relnamespace = ns.phys_oid
          AND c.relname IN ('agents', 'agent_commits', 'schedules', 'acp_client_configs')
    )
"""

private const val CanonicalPatchMismatchProsrcSha256: String =
    "53829f2617f3812b54e32267f26668984f6c2cd693ae9328e45caef99a305cd8"

private const val CanonicalHistoryPositionProsrcSha256: String =
    "b66a3b6728575444fe40eff4d6c199ef58383678885bf2a06150d1136fc07a0d"

private const val CanonicalHistoryFrontierProsrcSha256: String =
    "de5b9810d7c3d23e87a074c1da75d9fcff8b39633920389ad0196673c8f344c7"

// L0/L1 R8 logical read-only guard: verifies <schema>_v24_ro + <physical> + pg_catalog (+ optional
// trailing pg_temp_N) search_path names & exact namespace OIDs, regclass/regprocedure resolution,
// logical barrier view pg_depend + semantic viewdef invariants (join key, pre-image comparison,
// dual pre/post publicity filter, mismatch function, preview reading logical commits), exact R8
// position/frontier/mismatch function proconfig + canonical prosrc SHA-256, dedicated NOLOGIN
// non-privileged RO view owner isolation, physical 4 RLS tables + exact 9 policies +
// row_security_active, zero privileges on private tables/columns & physical history bypass,
// RR nonce + owner buckets, and returns the exact 5 merged public relation OIDs.
private const val CheckReadOnlyLogicalSql = """
    WITH params AS (
        SELECT ?::text AS phys_schema,
               ?::text AS ro_schema,
               ?::text AS expected_user,
               ?::name[] AS user_calls,
               ?::name[] AS private_rels
    ), ns AS (
        SELECT p.*,
               pn.oid AS phys_oid,
               rn.oid AS ro_oid,
               'pg_catalog'::pg_catalog.regnamespace::pg_catalog.oid AS pg_catalog_oid,
               pg_catalog.pg_my_temp_schema() AS temp_oid
        FROM params p
        JOIN pg_catalog.pg_namespace pn ON pn.nspname = p.phys_schema
        JOIN pg_catalog.pg_namespace rn ON rn.nspname = p.ro_schema
    ), pub AS (
        SELECT
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.phys_oid AND c.relname = 'agents' AND c.relkind = 'r') AS oid_agents,
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.phys_oid AND c.relname = 'acp_client_configs' AND c.relkind = 'r') AS oid_acp,
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.phys_oid AND c.relname = 'session_catalog_view' AND c.relkind = 'v') AS oid_scv,
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.phys_oid AND c.relname = 'agent_commits' AND c.relkind = 'r') AS oid_phys_commits,
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.phys_oid AND c.relname = 'kodex_v24_commit_patch' AND c.relkind = 'r') AS oid_patch,
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.ro_oid AND c.relname = 'agent_commits' AND c.relkind = 'v') AS oid_commits,
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.ro_oid AND c.relname = 'agent_timeline_preview_view' AND c.relkind = 'v') AS oid_preview,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.ro_oid AND p.proname = 'agent_history_position' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint') AS fn_pos,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.ro_oid AND p.proname = 'agent_history_frontier' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint') AS fn_frontier,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.ro_oid AND p.proname = 'kodex_v24_patch_mismatch' AND pg_catalog.oidvectortypes(p.proargtypes) = '') AS fn_mismatch,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.phys_oid AND p.proname = 'is_public_agent_commit' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text, jsonb') AS fn_public,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.phys_oid AND p.proname = 'agent_sql_owner_ids' AND pg_catalog.oidvectortypes(p.proargtypes) = '') AS fn_owner_ids,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.phys_oid AND p.proname = 'agent_history_position' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint') AS fn_phys_pos,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.phys_oid AND p.proname = 'agent_history_frontier' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint') AS fn_phys_frontier
        FROM ns
    ), proofs AS MATERIALIZED (
        SELECT token FROM agent_sql_owner_ids() AS owners(token)
    ), buckets AS (
        SELECT pg_catalog.left(token, 2) AS prefix, ':' || pg_catalog.string_agg(token, ':') || ':' AS proofs
        FROM proofs GROUP BY pg_catalog.left(token, 2)
    )
    SELECT
        current_user = session_user AND current_user = ns.expected_user
        AND pg_catalog.current_setting('default_transaction_read_only') = 'on'
        AND pg_catalog.current_setting('transaction_read_only') = 'on'
        AND pg_catalog.current_setting('transaction_isolation') = 'repeatable read'
        AND pg_catalog.current_setting('standard_conforming_strings') = 'on'
        AND (SELECT pg_catalog.bool_and(pg_catalog.set_config('kodex.agent_owners_' || prefix, proofs, true) = proofs) FROM buckets)
        AND NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
        AND NOT EXISTS (SELECT FROM pg_catalog.pg_auth_members WHERE member = r.oid)
        AND pg_catalog.current_schema() = ns.ro_schema
        AND (
            (ns.temp_oid = 0::pg_catalog.oid
             AND pg_catalog.current_schemas(false) = ARRAY[ns.ro_schema, ns.phys_schema, 'pg_catalog']::pg_catalog.name[]
             AND pg_catalog.current_schemas(true) = ARRAY[ns.ro_schema, ns.phys_schema, 'pg_catalog']::pg_catalog.name[]
             AND (
                 SELECT pg_catalog.array_agg(n.oid ORDER BY s.ord)
                 FROM pg_catalog.unnest(pg_catalog.current_schemas(false)) WITH ORDINALITY AS s(nspname, ord)
                 LEFT JOIN pg_catalog.pg_namespace n ON n.nspname = s.nspname
             ) = ARRAY[ns.ro_oid, ns.phys_oid, ns.pg_catalog_oid])
            OR (ns.temp_oid <> 0::pg_catalog.oid
                AND pg_catalog.current_schemas(false) = ARRAY[
                    ns.ro_schema,
                    ns.phys_schema,
                    'pg_catalog',
                    (SELECT tn.nspname FROM pg_catalog.pg_namespace tn WHERE tn.oid = ns.temp_oid)
                ]::pg_catalog.name[]
                AND pg_catalog.current_schemas(true) = ARRAY[
                    ns.ro_schema,
                    ns.phys_schema,
                    'pg_catalog',
                    (SELECT tn.nspname FROM pg_catalog.pg_namespace tn WHERE tn.oid = ns.temp_oid)
                ]::pg_catalog.name[]
                AND (
                    SELECT pg_catalog.array_agg(n.oid ORDER BY s.ord)
                    FROM pg_catalog.unnest(pg_catalog.current_schemas(false)) WITH ORDINALITY AS s(nspname, ord)
                    LEFT JOIN pg_catalog.pg_namespace n ON n.nspname = s.nspname
                ) = ARRAY[ns.ro_oid, ns.phys_oid, ns.pg_catalog_oid, ns.temp_oid])
        )
        AND NOT pg_catalog.has_schema_privilege(ns.ro_oid, 'CREATE')
        AND NOT pg_catalog.has_schema_privilege(ns.phys_oid, 'CREATE')
        AND pub.oid_agents IS NOT NULL AND pub.oid_acp IS NOT NULL AND pub.oid_scv IS NOT NULL
        AND pub.oid_phys_commits IS NOT NULL AND pub.oid_patch IS NOT NULL
        AND pub.oid_commits IS NOT NULL AND pub.oid_preview IS NOT NULL
        AND pub.fn_pos IS NOT NULL AND pub.fn_frontier IS NOT NULL AND pub.fn_mismatch IS NOT NULL
        AND pub.fn_public IS NOT NULL AND pub.fn_owner_ids IS NOT NULL
        AND 'agents'::regclass::oid = pub.oid_agents
        AND 'acp_client_configs'::regclass::oid = pub.oid_acp
        AND 'session_catalog_view'::regclass::oid = pub.oid_scv
        AND 'agent_commits'::regclass::oid = pub.oid_commits
        AND 'agent_timeline_preview_view'::regclass::oid = pub.oid_preview
        AND 'agent_history_position(integer,bigint)'::regprocedure::oid = pub.fn_pos
        AND 'agent_history_frontier(integer,bigint)'::regprocedure::oid = pub.fn_frontier
        AND 'is_public_agent_commit(text,jsonb)'::regprocedure::oid = pub.fn_public
        AND 'agent_sql_owner_ids()'::regprocedure::oid = pub.fn_owner_ids
        AND (pub.fn_phys_pos IS NULL OR NOT pg_catalog.has_function_privilege(pub.fn_phys_pos, 'EXECUTE'))
        AND (pub.fn_phys_frontier IS NULL OR NOT pg_catalog.has_function_privilege(pub.fn_phys_frontier, 'EXECUTE'))
        AND EXISTS (
            SELECT 1 FROM pg_catalog.pg_proc p
            WHERE p.oid = pub.fn_mismatch
              AND NOT p.prosecdef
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
              ) = '$CanonicalPatchMismatchProsrcSha256'
        )
        AND EXISTS (
            SELECT 1 FROM pg_catalog.pg_proc p
            WHERE p.oid = pub.fn_pos
              AND NOT p.prosecdef
              AND p.prosqlbody IS NULL
              AND p.proconfig = ARRAY[
                  'search_path=' || pg_catalog.quote_ident(ns.ro_schema) || ', ' ||
                  pg_catalog.quote_ident(ns.phys_schema) || ', pg_catalog, pg_temp'
              ]::pg_catalog.text[]
              AND pg_catalog.encode(
                  pg_catalog.sha256(
                      pg_catalog.convert_to(
                          pg_catalog.btrim(pg_catalog.regexp_replace(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), '[[:space:]]+', ' ', 'g')),
                          'UTF8'
                      )
                  ),
                  'hex'
              ) = '$CanonicalHistoryPositionProsrcSha256'
        )
        AND EXISTS (
            SELECT 1 FROM pg_catalog.pg_proc p
            WHERE p.oid = pub.fn_frontier
              AND NOT p.prosecdef
              AND p.prosqlbody IS NULL
              AND p.proconfig = ARRAY[
                  'search_path=' || pg_catalog.quote_ident(ns.ro_schema) || ', ' ||
                  pg_catalog.quote_ident(ns.phys_schema) || ', pg_catalog, pg_temp'
              ]::pg_catalog.text[]
              AND pg_catalog.encode(
                  pg_catalog.sha256(
                      pg_catalog.convert_to(
                          pg_catalog.btrim(pg_catalog.regexp_replace(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), '[[:space:]]+', ' ', 'g')),
                          'UTF8'
                      )
                  ),
                  'hex'
              ) = '$CanonicalHistoryFrontierProsrcSha256'
        )
        AND NOT EXISTS (
            SELECT FROM pg_catalog.pg_proc p
            WHERE p.proname = ANY (ns.user_calls)
              AND (
                  (p.pronamespace <> 'pg_catalog'::regnamespace AND p.oid NOT IN (pub.fn_pos, pub.fn_frontier, pub.fn_public))
                  OR p.prosecdef
                  OR (p.provolatile = 'v' AND p.proname NOT IN
                      ('pg_sleep', 'pg_sleep_for', 'pg_sleep_until', 'clock_timestamp', 'timeofday',
                       'random', 'gen_random_uuid', 'pg_backend_pid'))
              )
              AND pg_catalog.has_function_privilege(p.oid, 'EXECUTE')
        )
        AND EXISTS (
            SELECT 1 FROM pg_catalog.pg_class vc
            JOIN pg_catalog.pg_roles vo ON vo.oid = vc.relowner
            WHERE vc.oid = pub.oid_commits
              AND NOT (vo.rolsuper OR vo.rolcreaterole OR vo.rolcreatedb OR vo.rolreplication OR vo.rolbypassrls OR vo.rolcanlogin)
              AND NOT pg_catalog.has_table_privilege(vo.oid, pub.oid_agents, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                  CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
              AND NOT pg_catalog.has_table_privilege(vo.oid, pub.oid_phys_commits, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                  CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
              AND NOT pg_catalog.has_table_privilege(vo.oid, pub.oid_patch, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                  CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
              AND (pg_catalog.pg_relation_is_updatable(vc.oid, false) & 28) = 0
              AND 'security_barrier=true' = ANY(COALESCE(vc.reloptions, ARRAY[]::text[]))
              AND NOT ('security_invoker=true' = ANY(COALESCE(vc.reloptions, ARRAY[]::text[])))
              AND EXISTS (
                  SELECT 1 FROM pg_catalog.pg_rewrite rw
                  JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                  WHERE rw.ev_class = vc.oid AND rw.rulename = '_RETURN'
                    AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass AND d.refobjid = pub.oid_phys_commits
              )
              AND EXISTS (
                  SELECT 1 FROM pg_catalog.pg_rewrite rw
                  JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                  WHERE rw.ev_class = vc.oid AND rw.rulename = '_RETURN'
                    AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass AND d.refobjid = pub.oid_patch
              )
              AND EXISTS (
                  SELECT 1 FROM pg_catalog.pg_rewrite rw
                  JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                  WHERE rw.ev_class = vc.oid AND rw.rulename = '_RETURN'
                    AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass AND d.refobjid = pub.fn_mismatch
              )
              AND EXISTS (
                  SELECT 1 FROM pg_catalog.pg_rewrite rw
                  JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                  WHERE rw.ev_class = vc.oid AND rw.rulename = '_RETURN'
                    AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass AND d.refobjid = pub.fn_public
              )
              AND NOT EXISTS (
                  SELECT 1 FROM pg_catalog.pg_rewrite rw
                  JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                  WHERE rw.ev_class = vc.oid AND rw.rulename = '_RETURN'
                    AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
                    AND d.refobjid NOT IN (vc.oid, pub.oid_phys_commits, pub.oid_patch)
              )
              AND NOT EXISTS (
                  SELECT 1 FROM pg_catalog.pg_rewrite rw
                  JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                  JOIN pg_catalog.pg_proc dp ON dp.oid = d.refobjid
                  WHERE rw.ev_class = vc.oid AND rw.rulename = '_RETURN'
                    AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                    AND dp.pronamespace <> 'pg_catalog'::pg_catalog.regnamespace
                    AND d.refobjid NOT IN (pub.fn_mismatch, pub.fn_public)
              )
              AND pg_catalog.has_table_privilege(vc.oid, 'SELECT')
              AND NOT pg_catalog.has_table_privilege(vc.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                  CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
        )
        AND EXISTS (
            SELECT 1 FROM pg_catalog.pg_class vp
            JOIN pg_catalog.pg_class vc ON vc.oid = pub.oid_commits
            WHERE vp.oid = pub.oid_preview
              AND vp.relowner = vc.relowner
              AND (pg_catalog.pg_relation_is_updatable(vp.oid, false) & 28) = 0
              AND 'security_barrier=true' = ANY(COALESCE(vp.reloptions, ARRAY[]::text[]))
              AND NOT ('security_invoker=true' = ANY(COALESCE(vp.reloptions, ARRAY[]::text[])))
              AND EXISTS (
                  SELECT 1 FROM pg_catalog.pg_rewrite rw
                  JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                  WHERE rw.ev_class = vp.oid AND rw.rulename = '_RETURN'
                    AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass AND d.refobjid = pub.oid_commits
              )
              AND NOT EXISTS (
                  SELECT 1 FROM pg_catalog.pg_rewrite rw
                  JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                  WHERE rw.ev_class = vp.oid AND rw.rulename = '_RETURN'
                    AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
                    AND d.refobjid NOT IN (vp.oid, pub.oid_commits)
              )
              AND EXISTS (
                  SELECT 1 FROM pg_catalog.pg_rewrite rw
                  JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                  WHERE rw.ev_class = vp.oid AND rw.rulename = '_RETURN'
                    AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass AND d.refobjid = pub.fn_public
              )
              AND NOT EXISTS (
                  SELECT 1 FROM pg_catalog.pg_rewrite rw
                  JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid = rw.oid AND d.deptype = 'n'
                  JOIN pg_catalog.pg_proc dp ON dp.oid = d.refobjid
                  WHERE rw.ev_class = vp.oid AND rw.rulename = '_RETURN'
                    AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                    AND dp.pronamespace <> 'pg_catalog'::pg_catalog.regnamespace
                    AND d.refobjid <> pub.fn_public
              )
              AND pg_catalog.has_table_privilege(vp.oid, 'SELECT')
              AND NOT pg_catalog.has_table_privilege(vp.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                  CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
        )
        AND EXISTS (
            SELECT 1 FROM pg_catalog.pg_class scv
            WHERE scv.oid = pub.oid_scv
              AND (pg_catalog.pg_relation_is_updatable(scv.oid, false) & 28) = 0
              AND 'security_invoker=true' = ANY(COALESCE(scv.reloptions, ARRAY[]::text[]))
              AND 'security_barrier=true' = ANY(COALESCE(scv.reloptions, ARRAY[]::text[]))
              AND pg_catalog.has_table_privilege(scv.oid, 'SELECT')
        )
        AND $ExpectedNineRlsPoliciesSql
        AND NOT EXISTS (
            SELECT FROM pg_catalog.pg_class c
            WHERE c.relnamespace = ns.phys_oid
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
              AND (
                  c.relname = ANY (ns.private_rels)
                  OR pg_catalog.starts_with(c.relname::text, 'cloud_')
                  OR pg_catalog.starts_with(c.relname::text, 'kodex_v24_')
                  OR c.relname IN ('agent_commits', 'agent_timeline_preview_view')
              )
              AND (
                  pg_catalog.has_table_privilege(c.oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                      CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
                  OR pg_catalog.has_any_column_privilege(c.oid, 'SELECT,INSERT,UPDATE,REFERENCES')
              )
        )
        AND NOT EXISTS (
            SELECT FROM pg_catalog.pg_class c
            WHERE c.relnamespace IN (ns.phys_oid, ns.ro_oid)
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
              AND c.oid NOT IN (pub.oid_agents, pub.oid_acp, pub.oid_scv, pub.oid_commits, pub.oid_preview)
              AND (
                  pg_catalog.has_table_privilege(c.oid, 'SELECT')
                  OR pg_catalog.has_any_column_privilege(c.oid, 'SELECT')
              )
        ),
        pub.oid_agents,
        pub.oid_acp,
        pub.oid_scv,
        pub.oid_commits,
        pub.oid_preview
    FROM ns
    CROSS JOIN pub
    JOIN pg_catalog.pg_roles r ON r.rolname = current_user
"""

private const val ReadOnlyLogicalViewDefsSql = """
    SELECT
        pg_catalog.pg_get_viewdef(?::pg_catalog.oid, false),
        pg_catalog.pg_get_viewdef(?::pg_catalog.oid, false),
        pg_catalog.quote_ident(?::pg_catalog.text),
        pg_catalog.quote_ident(?::pg_catalog.text)
"""

// Final F physical read-only guard: verifies <physical> + pg_catalog (+ optional trailing pg_temp_N)
// search_path names & exact namespace OIDs, regclass/regprocedure resolution, physical 4 RLS tables +
// exact 9 policies + row_security_active, zero privileges on private tables/columns (including schedules),
// RR nonce + owner buckets, and returns the exact 5 physical public relation OIDs.
private const val CheckReadOnlyPhysicalSql = """
    WITH params AS (
        SELECT ?::text AS phys_schema,
               ?::text AS expected_user,
               ?::name[] AS user_calls,
               ?::name[] AS private_rels
    ), ns AS (
        SELECT p.*,
               pn.oid AS phys_oid,
               'pg_catalog'::pg_catalog.regnamespace::pg_catalog.oid AS pg_catalog_oid,
               pg_catalog.pg_my_temp_schema() AS temp_oid
        FROM params p
        JOIN pg_catalog.pg_namespace pn ON pn.nspname = p.phys_schema
    ), pub AS (
        SELECT
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.phys_oid AND c.relname = 'agents' AND c.relkind = 'r') AS oid_agents,
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.phys_oid AND c.relname = 'acp_client_configs' AND c.relkind = 'r') AS oid_acp,
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.phys_oid AND c.relname = 'session_catalog_view' AND c.relkind = 'v') AS oid_scv,
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.phys_oid AND c.relname = 'agent_commits' AND c.relkind = 'r') AS oid_commits,
            (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns.phys_oid AND c.relname = 'agent_timeline_preview_view' AND c.relkind = 'v') AS oid_preview,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.phys_oid AND p.proname = 'agent_history_position' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint') AS fn_pos,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.phys_oid AND p.proname = 'agent_history_frontier' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint') AS fn_frontier,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.phys_oid AND p.proname = 'is_public_agent_commit' AND pg_catalog.oidvectortypes(p.proargtypes) = 'text, jsonb') AS fn_public,
            (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = ns.phys_oid AND p.proname = 'agent_sql_owner_ids' AND pg_catalog.oidvectortypes(p.proargtypes) = '') AS fn_owner_ids
        FROM ns
    ), proofs AS MATERIALIZED (
        SELECT token FROM agent_sql_owner_ids() AS owners(token)
    ), buckets AS (
        SELECT pg_catalog.left(token, 2) AS prefix, ':' || pg_catalog.string_agg(token, ':') || ':' AS proofs
        FROM proofs GROUP BY pg_catalog.left(token, 2)
    )
    SELECT
        current_user = session_user AND current_user = ns.expected_user
        AND pg_catalog.current_setting('default_transaction_read_only') = 'on'
        AND pg_catalog.current_setting('transaction_read_only') = 'on'
        AND pg_catalog.current_setting('transaction_isolation') = 'repeatable read'
        AND pg_catalog.current_setting('standard_conforming_strings') = 'on'
        AND (SELECT pg_catalog.bool_and(pg_catalog.set_config('kodex.agent_owners_' || prefix, proofs, true) = proofs) FROM buckets)
        AND NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
        AND NOT EXISTS (SELECT FROM pg_catalog.pg_auth_members WHERE member = r.oid)
        AND pg_catalog.current_schema() = ns.phys_schema
        AND (
            (ns.temp_oid = 0::pg_catalog.oid
             AND pg_catalog.current_schemas(false) = ARRAY[ns.phys_schema, 'pg_catalog']::pg_catalog.name[]
             AND pg_catalog.current_schemas(true) = ARRAY[ns.phys_schema, 'pg_catalog']::pg_catalog.name[]
             AND (
                 SELECT pg_catalog.array_agg(n.oid ORDER BY s.ord)
                 FROM pg_catalog.unnest(pg_catalog.current_schemas(false)) WITH ORDINALITY AS s(nspname, ord)
                 LEFT JOIN pg_catalog.pg_namespace n ON n.nspname = s.nspname
             ) = ARRAY[ns.phys_oid, ns.pg_catalog_oid])
            OR (ns.temp_oid <> 0::pg_catalog.oid
                AND pg_catalog.current_schemas(false) = ARRAY[
                    ns.phys_schema,
                    'pg_catalog',
                    (SELECT tn.nspname FROM pg_catalog.pg_namespace tn WHERE tn.oid = ns.temp_oid)
                ]::pg_catalog.name[]
                AND pg_catalog.current_schemas(true) = ARRAY[
                    ns.phys_schema,
                    'pg_catalog',
                    (SELECT tn.nspname FROM pg_catalog.pg_namespace tn WHERE tn.oid = ns.temp_oid)
                ]::pg_catalog.name[]
                AND (
                    SELECT pg_catalog.array_agg(n.oid ORDER BY s.ord)
                    FROM pg_catalog.unnest(pg_catalog.current_schemas(false)) WITH ORDINALITY AS s(nspname, ord)
                    LEFT JOIN pg_catalog.pg_namespace n ON n.nspname = s.nspname
                ) = ARRAY[ns.phys_oid, ns.pg_catalog_oid, ns.temp_oid])
        )
        AND NOT pg_catalog.has_schema_privilege(ns.phys_oid, 'CREATE')
        AND pub.oid_agents IS NOT NULL AND pub.oid_acp IS NOT NULL AND pub.oid_scv IS NOT NULL
        AND pub.oid_commits IS NOT NULL AND pub.oid_preview IS NOT NULL
        AND pub.fn_pos IS NOT NULL AND pub.fn_frontier IS NOT NULL AND pub.fn_public IS NOT NULL AND pub.fn_owner_ids IS NOT NULL
        AND 'agents'::regclass::oid = pub.oid_agents
        AND 'acp_client_configs'::regclass::oid = pub.oid_acp
        AND 'session_catalog_view'::regclass::oid = pub.oid_scv
        AND 'agent_commits'::regclass::oid = pub.oid_commits
        AND 'agent_timeline_preview_view'::regclass::oid = pub.oid_preview
        AND 'agent_history_position(integer,bigint)'::regprocedure::oid = pub.fn_pos
        AND 'agent_history_frontier(integer,bigint)'::regprocedure::oid = pub.fn_frontier
        AND 'is_public_agent_commit(text,jsonb)'::regprocedure::oid = pub.fn_public
        AND 'agent_sql_owner_ids()'::regprocedure::oid = pub.fn_owner_ids
        AND NOT EXISTS (
            SELECT FROM pg_catalog.pg_proc p
            WHERE p.proname = ANY (ns.user_calls)
              AND (
                  (p.pronamespace <> 'pg_catalog'::regnamespace AND p.oid NOT IN (pub.fn_pos, pub.fn_frontier, pub.fn_public))
                  OR p.prosecdef
                  OR (p.provolatile = 'v' AND p.proname NOT IN
                      ('pg_sleep', 'pg_sleep_for', 'pg_sleep_until', 'clock_timestamp', 'timeofday',
                       'random', 'gen_random_uuid', 'pg_backend_pid'))
              )
              AND pg_catalog.has_function_privilege(p.oid, 'EXECUTE')
        )
        AND $ExpectedNineRlsPoliciesSql
        AND NOT EXISTS (
            SELECT FROM pg_catalog.pg_class c
            WHERE c.relnamespace = ns.phys_oid
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
              AND (
                  c.relname = ANY (ns.private_rels)
                  OR pg_catalog.starts_with(c.relname::text, 'cloud_')
                  OR pg_catalog.starts_with(c.relname::text, 'kodex_v24_')
              )
              AND (
                  pg_catalog.has_table_privilege(c.oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                      CASE WHEN pg_catalog.current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
                  OR pg_catalog.has_any_column_privilege(c.oid, 'SELECT,INSERT,UPDATE,REFERENCES')
              )
        )
        AND NOT EXISTS (
            SELECT FROM pg_catalog.pg_class c
            WHERE c.relnamespace = ns.phys_oid
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
              AND c.oid NOT IN (pub.oid_agents, pub.oid_acp, pub.oid_scv, pub.oid_commits, pub.oid_preview)
              AND (
                  pg_catalog.has_table_privilege(c.oid, 'SELECT')
                  OR pg_catalog.has_any_column_privilege(c.oid, 'SELECT')
              )
        ),
        pub.oid_agents,
        pub.oid_acp,
        pub.oid_scv,
        pub.oid_commits,
        pub.oid_preview
    FROM ns
    CROSS JOIN pub
    JOIN pg_catalog.pg_roles r ON r.rolname = current_user
"""

/** Reuse the driver's quote and comment handling for one statement and its routine calls. */
private fun inspectStatement(sql: String): Set<String> {
    val chars = sql.toCharArray()
    var i = 0
    var ended = false
    var first: String? = null
    var identifier: String? = null
    val calls = mutableSetOf<String>()
    while (i < chars.size) {
        val start = i
        val c = chars[i]
        val next = chars.getOrNull(i + 1)
        when {
            Parser.isSpace(c) -> i++
            c == '-' && next == '-' -> i = Parser.parseLineComment(chars, i) + 1
            c == '/' && next == '*' -> i = Parser.parseBlockComment(chars, i) + 1
            ended -> invalidStatement()
            c == ';' -> {
                if (first == null) invalidStatement()
                ended = true
                i++
            }
            c == '(' && first == null -> i++
            c == '"' || (c != '$' && Parser.isIdentifierStartChar(c)) -> {
                if (c == '"') {
                    var end = Parser.parseDoubleQuotes(chars, i)
                    while (end + 1 < chars.size && chars[end + 1] == '"') {
                        end = Parser.parseDoubleQuotes(chars, end + 1)
                    }
                    if (end >= chars.size) invalidStatement()
                    identifier = sql.substring(start + 1, end).replace("\"\"", "\"")
                    i = end + 1
                } else {
                    i++
                    while (i < chars.size && Parser.isIdentifierContChar(chars[i])) i++
                    identifier = sql.substring(start, i).lowercase()
                }
                when (identifier) {
                    "current_setting", "set_config", "pg_settings", "pg_show_all_settings", "pg_file_settings",
                    "agent_sql_owner_ids", "agent_sql_owner_token", "kodex_v24_patch_mismatch" -> denied()
                }
                if (first == null) first = identifier
            }
            else -> {
                if (first == null) denied()
                when (c) {
                    '(' -> identifier?.let { calls.add(it) }
                    '{', '}' -> denied() // No JDBC escape rewriting.
                    '&' -> if (identifier == "u" && next == '"') denied()
                    '\'' -> i = Parser.parseSingleQuotes(chars, i, true)
                    '$' -> i = Parser.parseDollarQuotes(chars, i)
                }
                identifier = null
                i++
            }
        }
    }
    when (first) {
        null -> invalidStatement()
        "select", "with", "values", "table", "explain" -> return calls
        else -> denied()
    }
}

// Merges the exact 5 verified public relation OIDs (in L: 2 views in <schema>_v24_ro + 3 relations
// in <physical>; in F: 5 relations in <physical>). Views keep derived = true (never disguised as base tables).
private const val CatalogByOidsSql = """
    SELECT c.relname, c.relkind IN ('v', 'm'), a.attname,
           CASE WHEN a.atttypid = 'timestamptz'::regtype THEN 'TIMESTAMPTZ'
                ELSE pg_catalog.upper(pg_catalog.format_type(a.atttypid, a.atttypmod)) END,
           NOT a.attnotnull,
           pg_catalog.array_position(pk.conkey, a.attnum),
           CASE WHEN row_number() OVER (PARTITION BY c.oid ORDER BY a.attnum) = 1 THEN ARRAY(
               SELECT pg_catalog.pg_get_indexdef(i.indexrelid)
               FROM pg_catalog.pg_index i
               WHERE i.indrelid = c.oid AND NOT i.indisprimary ORDER BY 1
           ) END
    FROM pg_catalog.pg_class c
    JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
    LEFT JOIN pg_catalog.pg_constraint pk ON pk.conrelid = c.oid AND pk.contype = 'p'
    WHERE c.oid = ANY (?::oid[])
      AND c.relkind IN ('r', 'p', 'v', 'm')
      AND pg_catalog.has_table_privilege(c.oid, 'SELECT')
    ORDER BY c.relname, a.attnum
"""

private fun schemaFromCatalog(rs: ResultSet, privateRelations: Array<String>): AgentSqlSchemaResult {
    val relations = buildList<AgentSqlRelation> {
        var more = rs.next()
        while (more) {
            val name = rs.getString(1)
            if (name in privateRelations || name.startsWith("cloud_") || name.startsWith("kodex_v24_")) denied()
            val derived = rs.getBoolean(2)
            val indices = (rs.getArray(7)?.array as? Array<*>)?.map { it.toString() }.orEmpty()
            val columns = mutableListOf<AgentSqlColumn>()
            val keys = sortedMapOf<Int, String>()
            do {
                val column = rs.getString(3)
                columns.add(AgentSqlColumn(column, rs.getString(4), rs.getBoolean(5)))
                rs.getInt(6).takeIf { !rs.wasNull() }?.let { keys[it] = column }
                more = rs.next()
            } while (more && rs.getString(1) == name)
            add(AgentSqlRelation(name, derived, columns, keys.values.toList(), indices))
        }
    }
    if (relations.size != PublicReadOnlyRelationNames.size ||
        relations.mapTo(HashSet()) { it.name } != PublicReadOnlyRelationNames
    ) {
        denied()
    }
    return SchemaGuide.copy(relations = relations)
}

private val responsesPaths = listOf(
    "$.diagnostics.requested_model", "$.diagnostics.responses.logical_request_id",
    "$.diagnostics.responses.provider_id", "$.diagnostics.responses.started_at",
    "$.diagnostics.responses.duration_ns", "$.diagnostics.responses.outcome", "$.diagnostics.responses.reason",
) + listOf(
    "start_ns", "transport", "outcome", "stage", "reason", "http_status",
    "connection_generation", "connection_reused", "handshake_ns", "request_mode",
    "request_raw_bytes", "request_full_raw_bytes", "request_encoded_bytes", "request_encoding", "provider_in_flight",
    "prepare_ns", "submit_ns", "enqueue_ns", "first_inbound_ns", "first_progress_ns",
    "response_end_ns", "duration_ns", "consume_count", "consume_max_ns", "consume_total_ns",
).map { "$.diagnostics.responses.attempts[*].$it" }

private val SchemaGuide = AgentSqlSchemaResult(
    relations = emptyList(),
    functions = listOf(
        "avg", "coalesce", "count", "jsonb_array_elements", "jsonb_array_length", "jsonb_extract_path_text",
        *ReadOnlyFunctions.map { it.substringBefore('(') }.toTypedArray(),
        "max", "min", "round", "sum",
    ),
    payloadPaths = io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType.entries.associate {
        it.wireName to listOf("$.type")
    } + mapOf(
        "CompactionPoint" to listOf(
            "$.type",
            "$.retained_items",
            "$.artifact.type",
            "$.artifact.summary",
            "$.artifact.through_commit_index",
            "$.artifact.through_part_index",
            "$.active",
            "$.window_state.v",
            "$.window_state.anchor",
            "$.window_state.groups",
        ),
        "Snapshot.LlmSettings" to listOf("$.cwd.environmentId", "$.cwd.path", "$.runner.type", "$.runner.providerConfig"),
        "Snapshot.AskUser" to listOf("$.entries[*].ask_id", "$.entries[*].answer"),
        "Snapshot.PendingTools" to listOf("$.items[*].type", "$.items[*].call_id", "$.items[*].outcome_frozen", "$.items[*].started_at"),
        "Continuation" to listOf("$.type", "$.reason"),
        "IndexEvent.NoSteer.ProgressNote" to listOf("$.message", "$.system_notice"),
        "Work.Event.TerminalExited" to listOf("$.terminal_id", "$.status", "$.exit_code", "$.session_id"),
        "IndexEvent.Steer.SubagentAsk" to listOf("$.child_agent_id", "$.ask_id", "$.child_revert_clock"),
        "Log.ProviderRequest.Response" to listOf("$.total_tokens", "$.output_tokens", "$.elapsed_ns", "$.ttft_ns", "$.retries") + responsesPaths,
        "Log.Other.ResponsesObservation" to responsesPaths,
    ),
    examples = listOf(
        AgentSqlExample(
            title = "Recently updated visible sessions (your own, or your tenant's for admins and owners)",
            sql = "SELECT root_agent_id, owner_user_id, cwd_environment, cwd_path, provider_config, name, session_type, frontier_is_error, updated_at FROM session_catalog_view " +
                "WHERE archived_at IS NULL ORDER BY updated_at DESC NULLS LAST, root_agent_id DESC LIMIT 30",
        ),
        AgentSqlExample(
            title = "Turn status, clocks, and durable projection columns for Agent 12",
            sql = "SELECT agent_id, turn_status, turn_clock, revert_clock, durable_phase, durable_version, has_pending_ask, root_agent_id, head_commit_index, child_count, activity_at, cancelling_handoff_pending FROM agents WHERE agent_id = 12",
        ),
        AgentSqlExample(
            title = "Non-parked visible agents (turn_status in 'open' or 'interrupted', using idx_agents_turn_non_parked)",
            sql = "SELECT agent_id, turn_status, turn_clock, durable_phase, durable_version, has_pending_ask, activity_at, cancelling_handoff_pending FROM agents WHERE turn_status <> 'parked' ORDER BY agent_id ASC LIMIT 30",
        ),
        AgentSqlExample(
            title = "Transparent CompactionPoint.Window checkpoints for Agent 12",
            sql = "SELECT commit_index, part_index, payload->>'type' AS window_type, payload->'artifact'->>'type' AS artifact_type, jsonb_array_length(payload->'retained_items') AS retained_count, jsonb_array_length(payload->'active') AS active_count FROM agent_commits WHERE agent_id = 12 AND commit_type = 'CompactionPoint' ORDER BY commit_index DESC, part_index DESC LIMIT 10",
        ),
        AgentSqlExample(
            title = "Timeline previews for Agent 12 (up to 10 older index groups before 42)",
            sql = "SELECT agent_id, commit_index, part_index, commit_type, created_at, payload_bytes, preview FROM agent_timeline_preview_view " +
                "WHERE agent_id = 12 AND commit_index IN (SELECT DISTINCT commit_index FROM agent_commits " +
                "WHERE agent_id = 12 AND commit_index < 42 ORDER BY commit_index DESC LIMIT 10) ORDER BY commit_index DESC, part_index DESC",
        ),
        AgentSqlExample(
            title = "Next page of timeline row keys for Agent 12 (after cursor index 42, part_index 1)",
            sql = "SELECT commit_index, part_index, commit_type, created_at FROM agent_commits " +
                "WHERE agent_id = 12 AND (commit_index, part_index) < (42, 1) ORDER BY commit_index DESC, part_index DESC LIMIT 30",
        ),
        AgentSqlExample(
            title = "Full payload for a selected timeline row (subject to the cell size limit)",
            sql = "SELECT payload FROM agent_commits WHERE agent_id = 12 AND commit_index = 42 AND part_index = 1",
        ),
        AgentSqlExample(
            title = "Progress notes for Agent 12",
            sql = "SELECT commit_index, part_index, payload->>'message' AS message, COALESCE((payload->>'system_notice')::boolean, false) AS system_notice FROM agent_commits " +
                "WHERE agent_id = 12 AND commit_type = 'IndexEvent.NoSteer' AND payload->>'type' = 'IndexEvent.NoSteer.ProgressNote' " +
                "ORDER BY commit_index DESC, part_index DESC LIMIT 30",
        ),
        AgentSqlExample(
            title = "Recent terminal exits for Agent 12",
            sql = "SELECT commit_index, part_index, " +
                "COALESCE(payload->>'terminal_id', payload->>'session_id') AS terminal_id, " +
                "COALESCE(payload->>'status', 'exited') AS status, " +
                "payload->>'exit_code' AS exit_code FROM agent_commits " +
                "WHERE agent_id = 12 AND commit_type = 'Work.Event' AND payload->>'type' = 'Work.Event.TerminalExited' " +
                "ORDER BY commit_index DESC, part_index DESC LIMIT 30",
        ),
        AgentSqlExample(
            title = "First progress and generation interval (can overlap) for Agent 12",
            sql = "SELECT commit_index, part_index, payload->>'ttft_ns' AS ttft_ns, " +
                "payload->>'elapsed_ns' AS elapsed_ns, " +
                "payload->>'total_tokens' AS total_tokens FROM agent_commits " +
                "WHERE agent_id = 12 AND commit_type = 'Log.ProviderRequest' AND payload->>'type' = 'Log.ProviderRequest.Response' " +
                "ORDER BY commit_index DESC, part_index DESC LIMIT 30",
        ),
        AgentSqlExample(
            title = "Responses attempts by provider and request start (ns offsets; in flight per process including self; " +
                "raw UTF-8 vs encoded HTTP bytes; WS enqueue is not a socket write)",
            sql = """
                WITH samples AS (
                  SELECT agent_id, commit_index, part_index, payload->'diagnostics'->'responses' AS r
                  FROM agent_commits WHERE agent_id IN (12, 13)
                    AND payload->>'type' IN ('Log.ProviderRequest.Response', 'Log.Other.ResponsesObservation')
                )
                SELECT agent_id, commit_index, part_index, r->>'logical_request_id' AS request_id,
                       r->>'provider_id' AS provider_id, r->>'started_at' AS started_at,
                       r->>'duration_ns' AS request_ns, r->>'outcome' AS request_outcome, n AS attempt,
                       a->>'transport' AS transport, a->>'connection_generation' AS generation,
                       a->>'connection_reused' AS reused, a->>'request_mode' AS mode,
                       a->>'request_raw_bytes' AS raw_bytes, a->>'request_full_raw_bytes' AS full_raw_bytes,
                       a->>'request_encoded_bytes' AS encoded_bytes, a->>'request_encoding' AS encoding,
                       a->>'provider_in_flight' AS in_flight, a->>'start_ns' AS start_ns,
                       a->>'prepare_ns' AS prepare_ns, a->>'handshake_ns' AS handshake_ns,
                       a->>'submit_ns' AS submit_ns, a->>'enqueue_ns' AS enqueue_ns,
                       a->>'first_inbound_ns' AS first_inbound_ns, a->>'first_progress_ns' AS first_progress_ns,
                       (a->>'first_progress_ns')::bigint - (a->>'submit_ns')::bigint AS wait_ns,
                       a->>'response_end_ns' AS response_end_ns, a->>'duration_ns' AS attempt_ns,
                       a->>'consume_count' AS events, a->>'consume_max_ns' AS consume_max_ns,
                       a->>'consume_total_ns' AS consume_total_ns, a->>'outcome' AS outcome,
                       a->>'stage' AS stage, a->>'reason' AS reason, a->>'http_status' AS status
                FROM samples LEFT JOIN LATERAL jsonb_array_elements(r->'attempts') WITH ORDINALITY t(a,n) ON true
                WHERE r->>'provider_id' = 'test-provider'
                  AND (r->>'started_at')::timestamptz >= '2026-12-16T02:00:00+08:00'
                  AND (r->>'started_at')::timestamptz < '2026-12-16T02:05:00+08:00'
                ORDER BY (r->>'started_at')::timestamptz, agent_id, commit_index, part_index, n LIMIT 60
            """.trimIndent(),
        ),
        AgentSqlExample(
            title = "Recent continuation changes, retries, and execution errors for Agent 12",
            sql = "SELECT commit_index, part_index, commit_type, created_at FROM agent_commits " +
                "WHERE agent_id = 12 AND (commit_type IN ('Continuation','Completed.Failure') OR payload->>'type' = 'Log.Other.Retry') " +
                "ORDER BY commit_index DESC, part_index DESC LIMIT 30",
        ),
    ),
)
