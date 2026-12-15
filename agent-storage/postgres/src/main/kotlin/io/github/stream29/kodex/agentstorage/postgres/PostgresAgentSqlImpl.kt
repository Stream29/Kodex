package io.github.stream29.kodex.agentstorage.postgres

import com.zaxxer.hikari.HikariDataSource
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.postgresql.util.PSQLException
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.sql.Types
import java.time.OffsetDateTime
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private class AgentSqlBudgetException(
    val code: PostgresAgentSqlError,
    message: String,
) : RuntimeException(message)

/**
 * PostgreSQL `kodex agent sql` read-only query engine executing strictly on [database]'s dedicated
 * read-only HikariCP pool (`kodex_sql_ro`).
 */
public class PostgresAgentSql(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    private val deadlineMillis: Long = PostgresAgentSqlDeadlineMillis,
    private val maxInputBytes: Int = PostgresAgentSqlInputBytes,
    private val maxCellBytes: Int = PostgresAgentSqlCellBytes,
    private val maxResultBytes: Int = PostgresAgentSqlResultBytes,
    private val maxResultRows: Int = PostgresAgentSqlResultRows,
    private val fetchSize: Int = PostgresAgentSqlFetchSize,
    maxConcurrentQueries: Int = PostgresAgentSqlMaxConcurrentQueries,
) {
    init {
        require(deadlineMillis > 0L) { "deadlineMillis must be positive: $deadlineMillis" }
        require(maxInputBytes > 0) { "maxInputBytes must be positive: $maxInputBytes" }
        require(maxCellBytes > 0) { "maxCellBytes must be positive: $maxCellBytes" }
        require(maxResultBytes > 0) { "maxResultBytes must be positive: $maxResultBytes" }
        require(maxResultRows in 1..PostgresAgentSqlResultRows) {
            "maxResultRows must be in 1..$PostgresAgentSqlResultRows: $maxResultRows"
        }
        require(fetchSize > 0) { "fetchSize must be positive: $fetchSize" }
        require(maxConcurrentQueries >= 1) { "maxConcurrentQueries must be >= 1: $maxConcurrentQueries" }
    }

    private val slots = Semaphore(permits = maxConcurrentQueries)

    /** Returns the machine-readable PostgreSQL `--schema` metadata for the public read-only model. */
    public fun schema(): PostgresAgentSqlSchemaResult = DefaultPostgresAgentSqlSchema

    /**
     * Executes one read-only PostgreSQL query with bounded concurrent admission, server-side
     * `statement_timeout`, `setFetchSize` streaming cursor budgets, and `Statement.cancel()` +
     * `HikariDataSource.evictConnection` cleanup on cancellation or timeout.
     */
    public suspend fun query(sql: String): PostgresAgentSqlQueryResult {
        val started = TimeSource.Monotonic.markNow()
        if (!slots.tryAcquire()) {
            return failed(started, PostgresAgentSqlError.BUSY, "All SQL query slots are in use on this backend.")
        }
        try {
            val trimmed = sql.trim()
            if (trimmed.isEmpty()) {
                return failed(started, PostgresAgentSqlError.INVALID_INPUT, "Pass one valid read-only SQL statement.")
            }
            if (sql.encodeToByteArray().size > maxInputBytes) {
                return failed(
                    started,
                    PostgresAgentSqlError.INVALID_INPUT,
                    "SQL input exceeds the $maxInputBytes-byte limit.",
                )
            }
            if (!isSingleSqlStatement(sql)) {
                return failed(
                    started,
                    PostgresAgentSqlError.INVALID_INPUT,
                    "Pass one valid read-only SQL statement.",
                )
            }
            val roDataSource = database.readOnlyDataSource
                ?: return failed(
                    started,
                    PostgresAgentSqlError.UNAVAILABLE,
                    "The read-only PostgreSQL pool (kodex_sql_ro) is not configured.",
                )

            val deadline = started + deadlineMillis.milliseconds
            val activeStatement = AtomicReference<Statement?>(null)
            val cancelledByCaller = AtomicBoolean(false)
            val shouldEvict = AtomicBoolean(false)

            val worker = CoroutineScope(dispatcher).async {
                executeStreamingQuery(
                    roDataSource = roDataSource,
                    sql = sql,
                    started = started,
                    deadline = deadline,
                    activeStatement = activeStatement,
                    cancelledByCaller = cancelledByCaller,
                    shouldEvict = shouldEvict,
                )
            }

            return try {
                worker.await()
            } catch (cancelled: CancellationException) {
                cancelledByCaller.set(true)
                shouldEvict.set(true)
                activeStatement.get()?.let { stmt ->
                    attemptCleanup("schedule statement cancellation") {
                        CancelExecutor.execute { attemptCleanup("cancel statement") { stmt.cancel() } }
                    }
                }
                withContext(NonCancellable) {
                    runCatching { worker.await() }.onFailure { failure ->
                        if (failure !is CancellationException &&
                            classifyPostgresSqlState(findSqlException(failure)?.sqlState) != PostgresErrorKind.QueryCanceled
                        ) {
                            logCleanupFailure("wait for cancelled query", failure)
                        }
                    }
                }
                throw cancelled
            } catch (budget: AgentSqlBudgetException) {
                failed(started, budget.code, budget.message ?: "Query budget exceeded.")
            } catch (error: Exception) {
                queryFailure(started, error)
            }
        } finally {
            slots.release()
        }
    }

    private fun executeStreamingQuery(
        roDataSource: HikariDataSource,
        sql: String,
        started: TimeMark,
        deadline: TimeMark,
        activeStatement: AtomicReference<Statement?>,
        cancelledByCaller: AtomicBoolean,
        shouldEvict: AtomicBoolean,
    ): PostgresAgentSqlQueryResult {
        val conn: Connection = try {
            roDataSource.connection
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return queryFailure(started, error, acquiringConnection = true)
        }
        var statement: PreparedStatement? = null
        var resultSet: ResultSet? = null
        try {
            conn.autoCommit = false
            conn.createStatement().use { setup ->
                setup.execute("SET LOCAL TRANSACTION READ ONLY")
                setup.execute("SET LOCAL statement_timeout = '${deadlineMillis}ms'")
                setup.execute("SET LOCAL lock_timeout = '${PostgresAgentSqlLockTimeoutMillis}ms'")
                setup.execute("SET LOCAL idle_in_transaction_session_timeout = '${PostgresAgentSqlIdleInTransactionTimeoutMillis}ms'")
            }

            if (cancelledByCaller.get()) {
                shouldEvict.set(true)
                throw CancellationException("Query cancelled before execution.")
            }
            if (deadline.hasPassedNow()) {
                shouldEvict.set(true)
                return failed(started, PostgresAgentSqlError.TIMEOUT, "Query deadline exceeded.")
            }

            statement = conn.prepareStatement(sql)
            statement.fetchSize = fetchSize
            activeStatement.set(statement)
            if (cancelledByCaller.get()) {
                shouldEvict.set(true)
                attemptCleanup("cancel statement") { statement.cancel() }
                throw CancellationException("Query cancelled during prepare.")
            }

            val hasResultSet = statement.execute()
            if (!hasResultSet) {
                return failed(started, PostgresAgentSqlError.INVALID_INPUT, "Pass one valid read-only SQL statement.")
            }
            resultSet = statement.resultSet
            val result = readResultSet(resultSet, started, deadline, cancelledByCaller, shouldEvict)
            return result
        } catch (error: Throwable) {
            // In particular, use() suppresses failure to close the setup statement when SET LOCAL fails.
            error.suppressed.forEach { logCleanupFailure("close query setup statement", it) }
            val sqlEx = findSqlException(error)
            val kind = classifyPostgresSqlState(sqlEx?.sqlState)
            if (cancelledByCaller.get() || kind == PostgresErrorKind.QueryCanceled || kind == PostgresErrorKind.ConnectionException) {
                shouldEvict.set(true)
            }
            throw error
        } finally {
            activeStatement.set(null)
            if (!attemptCleanup("close result set") { resultSet?.close() }) shouldEvict.set(true)
            if (!attemptCleanup("close statement") { statement?.close() }) shouldEvict.set(true)
            if (!shouldEvict.get() && !attemptCleanup("roll back read-only transaction") { conn.rollback() }) {
                shouldEvict.set(true)
            }
            if (shouldEvict.get()) {
                attemptCleanup("evict connection") { roDataSource.evictConnection(conn) }
            }
            attemptCleanup("close connection") { conn.close() }
        }
    }

    private fun readResultSet(
        rs: ResultSet,
        started: TimeMark,
        deadline: TimeMark,
        cancelledByCaller: AtomicBoolean,
        shouldEvict: AtomicBoolean,
    ): PostgresAgentSqlQueryResult {
        val meta = rs.metaData
        val columnCount = meta.columnCount
        val columns = (1..columnCount).map { meta.getColumnLabel(it) }
        val columnTypes = IntArray(columnCount) { meta.getColumnType(it + 1) }
        val columnTypeNames = Array(columnCount) { meta.getColumnTypeName(it + 1) }

        val framing = PostgresAgentSqlResultJson.encodeToString(
            PostgresAgentSqlQueryResult.serializer(),
            PostgresAgentSqlQueryResult(
                elapsedMillis = deadlineMillis,
                columns = columns,
                rows = emptyList(),
                truncated = false,
            ),
        ).encodeToByteArray().size
        if (framing > maxResultBytes) {
            throw AgentSqlBudgetException(
                PostgresAgentSqlError.VALUE_TOO_LARGE,
                "A cell or row exceeds the result allowance.",
            )
        }

        val rows = ArrayList<List<JsonElement>>()
        var encoded = framing
        var truncated = false
        while (rs.next()) {
            if (cancelledByCaller.get()) {
                shouldEvict.set(true)
                throw CancellationException("Query cancelled while streaming rows.")
            }
            if (deadline.hasPassedNow()) {
                shouldEvict.set(true)
                return failed(started, PostgresAgentSqlError.TIMEOUT, "Query deadline exceeded.")
            }
            if (rows.size == maxResultRows) {
                truncated = true
                break
            }
            val row = ArrayList<JsonElement>(columnCount)
            var rowSize = 2 // JSON array delimiters `[]`
            for (index in 0 until columnCount) {
                val cell = decodeSqlJsonCell(rs, index + 1, columnTypes[index], columnTypeNames[index], maxCellBytes)
                val cellEncodedSize = PostgresAgentSqlResultJson.encodeToString(JsonElement.serializer(), cell)
                    .encodeToByteArray().size
                rowSize += cellEncodedSize
                if (index != 0) ++rowSize
                if (rowSize > maxResultBytes - framing) {
                    throw AgentSqlBudgetException(
                        PostgresAgentSqlError.VALUE_TOO_LARGE,
                        "A cell or row exceeds the result allowance.",
                    )
                }
                row.add(cell)
            }
            val addition = rowSize + if (rows.isEmpty()) 0 else 1
            if (encoded + addition > maxResultBytes) {
                truncated = true
                break
            }
            rows.add(row)
            encoded += addition
        }
        return PostgresAgentSqlQueryResult(
            elapsedMillis = started.elapsedNow().inWholeMilliseconds,
            columns = columns,
            rows = rows,
            truncated = truncated,
        )
    }

    private fun queryFailure(
        started: TimeMark,
        error: Exception,
        acquiringConnection: Boolean = false,
    ): PostgresAgentSqlQueryResult = PostgresAgentSqlQueryResult(
        elapsedMillis = started.elapsedNow().inWholeMilliseconds,
        error = postgresAgentSqlDiagnostic(error, database.secrets, acquiringConnection),
    )

    private inline fun attemptCleanup(operation: String, block: () -> Unit): Boolean =
        runCatching(block).onFailure { logCleanupFailure(operation, it) }.isSuccess

    private fun logCleanupFailure(operation: String, failure: Throwable) {
        // Never attach a raw JDBC throwable to the log: its messages may contain a pool credential.
        AgentSqlLogger.warn {
            "PostgreSQL agent SQL cleanup could not $operation: " +
                postgresAgentSqlDiagnostic(failure, database.secrets).message
        }
    }
}

private val AgentSqlLogger = KotlinLogging.logger {}

internal fun postgresAgentSqlDiagnostic(
    error: Throwable,
    secrets: Collection<String>,
    acquiringConnection: Boolean = false,
): PostgresAgentSqlDiagnostic {
    val mapped = mapPostgresException(error, secrets)
    val sqlException = findSqlException(error)
    val sqlState = mapped.sqlState
    val (code, context) = when {
        acquiringConnection || mapped.kind == PostgresErrorKind.ConnectionException ->
            PostgresAgentSqlError.UNAVAILABLE to "The read-only PostgreSQL database is unavailable"
        mapped.kind == PostgresErrorKind.InsufficientPrivilege || mapped.kind == PostgresErrorKind.ReadOnlySqlTransaction ->
            PostgresAgentSqlError.DENIED to "The query is outside the public read-only model"
        mapped.kind == PostgresErrorKind.QueryCanceled ->
            PostgresAgentSqlError.TIMEOUT to "PostgreSQL cancelled the query"
        mapped.kind == PostgresErrorKind.LockNotAvailable ->
            PostgresAgentSqlError.TIMEOUT to "A PostgreSQL lock was not available"
        sqlState == "42601" ->
            PostgresAgentSqlError.INVALID_INPUT to "Invalid PostgreSQL syntax"
        else ->
            PostgresAgentSqlError.QUERY_FAILED to "PostgreSQL did not complete the query"
    }
    val position = (sqlException as? PSQLException)?.serverErrorMessage?.position
    val seen = HashSet<Throwable>()
    val reasons = linkedSetOf<String>()
    fun addReasons(first: Throwable?) {
        var current = first
        while (current != null && seen.add(current)) {
            val reason = current.message?.takeIf(String::isNotBlank)
            val type = current.javaClass
            reasons += if (current is PSQLException && reason != null) {
                reason
            } else {
                "${type.simpleName.ifEmpty { type.name }}${reason?.let { ": $it" }.orEmpty()}"
            }
            current = current.cause
        }
    }
    // Hikari can report the underlying server error through SQLException.nextException.
    addReasons(error)
    addReasons(sqlException)
    val reasonIncludesPosition = reasons.any { reason ->
        reason.lineSequence().any { it.trim() == "Position: $position" }
    }
    val message = buildString {
        append(context)
        if (sqlState != null) append(" (SQLSTATE ").append(sqlState).append(')')
        if (position != null && position > 0 && !reasonIncludesPosition) {
            append(" at position ").append(position)
        }
        append(": ").append(redactSecrets(reasons.joinToString("\nCaused by: "), secrets))
    }
    return PostgresAgentSqlDiagnostic(code, message)
}

private val CancelExecutor = Executors.newThreadPerTaskExecutor(
    Thread.ofVirtual().name("kodex-pg-sql-cancel-", 0).factory(),
)

/**
 * Verifies that [sql] contains exactly one PostgreSQL statement (allowing an optional trailing
 * semicolon and comments), while properly skipping single-quoted strings (including `E'...'`),
 * double-quoted identifiers, dollar-quoted strings (`$tag$...$tag$`), `--` line comments, and
 * nested `/* ... */` block comments.
 */
internal fun isSingleSqlStatement(sql: String): Boolean {
    var i = 0
    val n = sql.length
    var hasStatementToken = false
    var seenSemicolon = false

    while (i < n) {
        val c = sql[i]
        when {
            c.isWhitespace() -> i++
            c == '-' && i + 1 < n && sql[i + 1] == '-' -> {
                i += 2
                while (i < n && sql[i] != '\n') i++
            }
            c == '/' && i + 1 < n && sql[i + 1] == '*' -> {
                i += 2
                var depth = 1
                while (i < n && depth > 0) {
                    if (sql[i] == '/' && i + 1 < n && sql[i + 1] == '*') {
                        depth++
                        i += 2
                    } else if (sql[i] == '*' && i + 1 < n && sql[i + 1] == '/') {
                        depth--
                        i += 2
                    } else {
                        i++
                    }
                }
            }
            c == ';' -> {
                if (!hasStatementToken || seenSemicolon) return false
                seenSemicolon = true
                i++
            }
            else -> {
                if (seenSemicolon) return false
                hasStatementToken = true
                when {
                    (c == 'E' || c == 'e') && i + 1 < n && sql[i + 1] == '\'' -> {
                        i += 2
                        while (i < n) {
                            when (sql[i]) {
                                '\\' -> i += 2
                                '\'' -> if (i + 1 < n && sql[i + 1] == '\'') i += 2 else { i++; break }
                                else -> i++
                            }
                        }
                    }
                    c == '\'' -> {
                        i++
                        while (i < n) {
                            if (sql[i] == '\'') {
                                if (i + 1 < n && sql[i + 1] == '\'') i += 2 else { i++; break }
                            } else {
                                i++
                            }
                        }
                    }
                    c == '"' -> {
                        i++
                        while (i < n) {
                            if (sql[i] == '"') {
                                if (i + 1 < n && sql[i + 1] == '"') i += 2 else { i++; break }
                            } else {
                                i++
                            }
                        }
                    }
                    c == '$' -> {
                        val tagEnd = parseDollarQuoteTagEnd(sql, i)
                        if (tagEnd != -1) {
                            val tag = sql.substring(i, tagEnd + 1)
                            val close = sql.indexOf(tag, startIndex = tagEnd + 1)
                            i = if (close == -1) n else close + tag.length
                        } else {
                            i++
                        }
                    }
                    else -> i++
                }
            }
        }
    }
    return hasStatementToken
}

private fun parseDollarQuoteTagEnd(sql: String, start: Int): Int {
    val n = sql.length
    var i = start + 1
    if (i < n && sql[i] == '$') return i
    if (i >= n || !(sql[i].isLetter() || sql[i] == '_')) return -1
    i++
    while (i < n && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
    return if (i < n && sql[i] == '$') i else -1
}

private fun failed(
    mark: TimeMark,
    code: PostgresAgentSqlError,
    message: String,
): PostgresAgentSqlQueryResult = PostgresAgentSqlQueryResult(
    elapsedMillis = mark.elapsedNow().inWholeMilliseconds,
    error = PostgresAgentSqlDiagnostic(code, message),
)

private fun checkCellBytes(size: Int, maxCellBytes: Int) {
    if (size > maxCellBytes) {
        throw AgentSqlBudgetException(
            PostgresAgentSqlError.VALUE_TOO_LARGE,
            "A cell or row exceeds the result allowance.",
        )
    }
}

private fun decodeSqlJsonCell(
    rs: ResultSet,
    col: Int,
    jdbcType: Int,
    typeName: String,
    maxCellBytes: Int,
): JsonElement {
    val normalized = typeName.lowercase()
    if (jdbcType == Types.TIMESTAMP_WITH_TIMEZONE || normalized == "timestamptz") {
        val odt = rs.getObject(col, OffsetDateTime::class.java) ?: return JsonNull
        val text = odt.toInstant().toString()
        checkCellBytes(text.encodeToByteArray().size, maxCellBytes)
        return JsonPrimitive(text)
    }
    val raw = rs.getObject(col) ?: return JsonNull
    return when (raw) {
        is Boolean -> JsonPrimitive(raw)
        is Byte, is Short, is Int, is Long, is BigInteger ->
            buildJsonObject {
                put("type", "integer")
                put("value", raw.toString())
            }
        is BigDecimal -> {
            if (raw.scale() <= 0) {
                val text = raw.toBigInteger().toString()
                checkCellBytes(text.encodeToByteArray().size, maxCellBytes)
                buildJsonObject {
                    put("type", "integer")
                    put("value", text)
                }
            } else {
                val d = raw.toDouble()
                encodeDouble(d)
            }
        }
        is Float -> encodeDouble(raw.toDouble())
        is Double -> encodeDouble(raw)
        is ByteArray -> {
            checkCellBytes(raw.size, maxCellBytes)
            buildJsonObject {
                put("type", "blob")
                put("base64", Base64.Default.encode(raw))
            }
        }
        is String -> {
            checkCellBytes(raw.encodeToByteArray().size, maxCellBytes)
            JsonPrimitive(raw)
        }
        else -> {
            val text = raw.toString()
            checkCellBytes(text.encodeToByteArray().size, maxCellBytes)
            JsonPrimitive(text)
        }
    }
}

private fun encodeDouble(value: Double): JsonElement =
    if (value.isFinite()) {
        JsonPrimitive(value)
    } else {
        buildJsonObject {
            put("type", "real")
            put("value", if (value > 0.0) "+infinity" else if (value < 0.0) "-infinity" else "nan")
        }
    }

private fun pgColumn(name: String, type: String, nullable: Boolean = false) =
    PostgresAgentSqlColumn(name = name, postgresType = type, nullable = nullable)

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

private val DefaultPostgresAgentSqlSchema = PostgresAgentSqlSchemaResult(
    relations = listOf(
        PostgresAgentSqlRelation(
            name = "agents",
            derived = false,
            columns = listOf(
                pgColumn("agent_id", "INTEGER"),
                pgColumn("root_agent_id", "INTEGER"),
                pgColumn("parent_agent_id", "INTEGER", nullable = true),
                pgColumn("completion_status", "TEXT", nullable = true),
                pgColumn("completion_epoch", "BIGINT"),
                pgColumn("cache_nonce", "BIGINT"),
                pgColumn("turn_clock", "BIGINT"),
                pgColumn("stopped_through", "BIGINT"),
                pgColumn("active_lease_id", "TEXT", nullable = true),
                pgColumn("frontier_kind", "TEXT"),
                pgColumn("last_error_turn_clock", "BIGINT", nullable = true),
                pgColumn("has_pending_ask", "BOOLEAN"),
                pgColumn("cwd_environment", "TEXT"),
                pgColumn("cwd_path", "TEXT"),
                pgColumn("provider_config", "JSONB"),
            ),
            primaryKey = listOf("agent_id"),
            indices = listOf(
                "idx_agents_root_agent(root_agent_id)",
                "idx_agents_roots(agent_id) WHERE parent_agent_id IS NULL",
                "idx_agents_roots_active_frontier(frontier_kind, has_pending_ask, agent_id) WHERE parent_agent_id IS NULL AND (has_pending_ask OR frontier_kind IN ('await_pending', 'error'))",
                "idx_agents_acp_client_config((provider_config->>'clientConfigId')) WHERE provider_config->>'type' = 'acp'",
                "idx_agents_responses_provider((provider_config->>'providerId')) WHERE provider_config->>'type' = 'responses' AND provider_config->>'providerId' IS NOT NULL",
                "idx_agents_unclosed_turn(agent_id) WHERE stopped_through < turn_clock",
            ),
        ),
        PostgresAgentSqlRelation(
            name = "agent_commits",
            derived = false,
            columns = listOf(
                pgColumn("agent_id", "INTEGER"),
                pgColumn("commit_index", "INTEGER"),
                pgColumn("type", "TEXT"),
                pgColumn("created_at", "TIMESTAMPTZ"),
                pgColumn("payload_json", "TEXT"),
                pgColumn("source_event_id", "TEXT", nullable = true),
                pgColumn("id", "BIGINT"),
                pgColumn("ordinal", "INTEGER"),
            ),
            primaryKey = listOf("id"),
            indices = listOf(
                "idx_agent_commits_agent_index_ordinal(agent_id, commit_index, ordinal) UNIQUE",
                "idx_agent_commits_agent_type_index(agent_id, type, commit_index, ordinal)",
                "idx_agent_commits_source_event(agent_id, source_event_id) UNIQUE WHERE source_event_id IS NOT NULL",
            ),
        ),
        PostgresAgentSqlRelation(
            name = "agent_timeline_preview_view",
            derived = true,
            columns = listOf(
                pgColumn("agent_id", "INTEGER"),
                pgColumn("commit_index", "INTEGER"),
                pgColumn("type", "TEXT"),
                pgColumn("created_at", "TIMESTAMPTZ"),
                pgColumn("payload_bytes", "INTEGER"),
                pgColumn("preview", "TEXT"),
            ),
            primaryKey = emptyList(),
            indices = emptyList(),
        ),
        PostgresAgentSqlRelation(
            name = "session_catalog_view",
            derived = true,
            columns = listOf(
                pgColumn("root_agent_id", "INTEGER"),
                pgColumn("cwd_environment", "TEXT"),
                pgColumn("cwd_path", "TEXT"),
                pgColumn("provider_config", "JSONB"),
                pgColumn("name", "TEXT", nullable = true),
                pgColumn("archived_at", "TIMESTAMPTZ", nullable = true),
                pgColumn("session_lifecycle", "TEXT"),
                pgColumn("frontier_is_error", "BOOLEAN"),
                pgColumn("created_at", "TIMESTAMPTZ", nullable = true),
                pgColumn("updated_at", "TIMESTAMPTZ", nullable = true),
            ),
            primaryKey = listOf("root_agent_id"),
            indices = emptyList(),
        ),
        PostgresAgentSqlRelation(
            name = "acp_client_configs",
            derived = false,
            columns = listOf(
                pgColumn("config_id", "TEXT"),
                pgColumn("name", "TEXT"),
                pgColumn("environment_id", "TEXT"),
                pgColumn("command", "TEXT"),
                pgColumn("args_json", "TEXT"),
                pgColumn("defaults_json", "TEXT"),
                pgColumn("cached_config_options_json", "TEXT"),
                pgColumn("updated_at", "TIMESTAMPTZ"),
            ),
            primaryKey = listOf("config_id"),
            indices = listOf("idx_acp_client_configs_env(environment_id)"),
        ),
    ),
    functions = listOf(
        "avg",
        "coalesce",
        "count",
        "json_array_elements",
        "json_array_length",
        "json_extract_path_text",
        "max",
        "min",
        "round",
        "sum",
    ),
    payloadPaths = mapOf(
        "settings_snapshot" to listOf("$.cwd.environmentId", "$.cwd.path", "$.name", "$.runner.type", "$.runner.providerConfig"),
        "continuation" to listOf("$.revertClock", "$.cursor.type", "$.cursor.cwd", "$.cursor.providerId", "$.cursor.model", "$.cursor.clientConfigId"),
        "continuation_invalid" to listOf("$.reason"),
        "retry" to listOf("$.attempt", "$.message"),
        "error" to listOf("$.message"),
        "message_commit" to listOf("$.message"),
        "event_terminal_exited" to listOf("$.session_id", "$.exit_code"),
        "llm_request_meta_response" to listOf(
            "$.total_tokens", "$.output_tokens", "$.elapsed_ns", "$.ttft_ns", "$.retries",
        ) + responsesPaths,
        "responses_observation" to responsesPaths,
    ),
    examples = listOf(
        PostgresAgentSqlExample(
            title = "Recently updated sessions (Responses and ACP)",
            sql = "SELECT root_agent_id, cwd_environment, cwd_path, provider_config, name, session_lifecycle, frontier_is_error, updated_at FROM session_catalog_view " +
                "WHERE archived_at IS NULL ORDER BY updated_at DESC NULLS LAST, root_agent_id DESC LIMIT 30",
        ),
        PostgresAgentSqlExample(
            title = "Turn and revert clocks for Agent 12",
            sql = "SELECT agent_id, turn_clock, cache_nonce FROM agents WHERE agent_id = 12",
        ),
        PostgresAgentSqlExample(
            title = "Timeline previews for Agent 12 (up to 10 older index groups before 42)",
            sql = "SELECT agent_id, commit_index, type, created_at, payload_bytes, preview FROM agent_timeline_preview_view " +
                "WHERE agent_id = 12 AND commit_index IN (SELECT DISTINCT commit_index FROM agent_commits " +
                "WHERE agent_id = 12 AND commit_index < 42 ORDER BY commit_index DESC LIMIT 10) ORDER BY commit_index DESC, type",
        ),
        PostgresAgentSqlExample(
            title = "Next page of timeline row keys for Agent 12 (after cursor index 42, ordinal 1)",
            sql = "SELECT commit_index, ordinal, type, created_at FROM agent_commits " +
                "WHERE agent_id = 12 AND (commit_index, ordinal) < (42, 1) ORDER BY commit_index DESC, ordinal DESC LIMIT 30",
        ),
        PostgresAgentSqlExample(
            title = "Full payload for a selected timeline row (subject to the cell size limit)",
            sql = "SELECT payload_json FROM agent_commits WHERE agent_id = 12 AND commit_index = 42 AND ordinal = 1",
        ),
        PostgresAgentSqlExample(
            title = "Latest settings name for Agent 12",
            sql = "SELECT coalesce(payload_json::json->>'name', '') AS name FROM agent_commits " +
                "WHERE agent_id = 12 AND type = 'settings_snapshot' ORDER BY commit_index DESC, ordinal DESC LIMIT 1",
        ),
        PostgresAgentSqlExample(
            title = "Recent terminal exits for Agent 12",
            sql = "SELECT commit_index, ordinal, payload_json::json->>'session_id' AS terminal_id, " +
                "payload_json::json->>'exit_code' AS exit_code FROM agent_commits " +
                "WHERE agent_id = 12 AND type = 'event_terminal_exited' AND commit_index >= 0 " +
                "ORDER BY commit_index DESC, ordinal DESC LIMIT 30",
        ),
        PostgresAgentSqlExample(
            title = "First progress and generation interval (can overlap) for Agent 12",
            sql = "SELECT commit_index, ordinal, payload_json::json->>'ttft_ns' AS ttft_ns, " +
                "payload_json::json->>'elapsed_ns' AS elapsed_ns, " +
                "payload_json::json->>'total_tokens' AS total_tokens FROM agent_commits " +
                "WHERE agent_id = 12 AND type = 'llm_request_meta_response' AND commit_index >= 0 " +
                "ORDER BY commit_index DESC, ordinal DESC LIMIT 30",
        ),
        PostgresAgentSqlExample(
            title = "Responses attempts by provider and request start (ns offsets; in flight per process including self; " +
                "raw UTF-8 vs encoded HTTP bytes; WS enqueue is not a socket write)",
            sql = """
                WITH samples AS (
                  SELECT agent_id, commit_index, ordinal, payload_json::json->'diagnostics'->'responses' AS r
                  FROM agent_commits WHERE agent_id IN (12, 13)
                    AND type IN ('llm_request_meta_response', 'responses_observation')
                )
                SELECT agent_id, commit_index, ordinal, r->>'logical_request_id' AS request_id,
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
                FROM samples LEFT JOIN LATERAL json_array_elements(r->'attempts') WITH ORDINALITY t(a,n) ON true
                WHERE r->>'provider_id' = 'test-provider'
                  AND (r->>'started_at')::timestamptz >= '2026-12-16T02:00:00+08:00'
                  AND (r->>'started_at')::timestamptz < '2026-12-16T02:05:00+08:00'
                ORDER BY (r->>'started_at')::timestamptz, agent_id, commit_index, ordinal, n LIMIT 60
            """.trimIndent(),
        ),
        PostgresAgentSqlExample(
            title = "Recent continuation changes, retries, and execution errors for Agent 12",
            sql = "SELECT commit_index, ordinal, type, created_at FROM agent_commits " +
                "WHERE agent_id = 12 AND type IN ('continuation', 'continuation_invalid', 'retry', 'error') " +
                "ORDER BY commit_index DESC, ordinal DESC LIMIT 30",
        ),
    ),
)
