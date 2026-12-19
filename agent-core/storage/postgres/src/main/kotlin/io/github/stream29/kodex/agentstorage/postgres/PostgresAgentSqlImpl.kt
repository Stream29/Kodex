package io.github.stream29.kodex.agentstorage.postgres

import com.zaxxer.hikari.HikariDataSource
import io.github.oshai.kotlinlogging.KotlinLogging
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

private class SqlRejection(val code: PostgresAgentSqlError, override val message: String) : RuntimeException(message)

/** Both query and discovery use only the dedicated read-only pool. */
public class PostgresAgentSql(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    private val deadlineMillis: Long = PostgresAgentSqlDeadlineMillis,
    private val maxInputBytes: Int = PostgresAgentSqlInputBytes,
    private val maxCellBytes: Int = PostgresAgentSqlCellBytes,
    private val maxResultBytes: Int = PostgresAgentSqlResultBytes,
    private val maxResultRows: Int = PostgresAgentSqlResultRows,
    private val fetchSize: Int = PostgresAgentSqlFetchSize,
) {
    init {
        require(deadlineMillis > 0 && maxInputBytes > 0 && maxCellBytes > 0 && maxResultBytes > 0)
        require(maxResultRows in 1..PostgresAgentSqlResultRows && fetchSize > 0)
    }

    public suspend fun schema(): PostgresAgentSqlSchemaResult = try {
        execute(TimeSource.Monotonic.markNow(), CatalogSql, emptySet()) { schemaFromCatalog(it) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        throw IllegalStateException(postgresAgentSqlDiagnostic(error, database.secrets).message)
    }

    public suspend fun query(sql: String): PostgresAgentSqlQueryResult {
        val started = TimeSource.Monotonic.markNow()
        return try {
            if (sql.length > maxInputBytes || sql.encodeToByteArray().size > maxInputBytes || '\u0000' in sql) {
                throw SqlRejection(PostgresAgentSqlError.INVALID_INPUT, "Expected UTF-8 SQL up to $maxInputBytes bytes without NUL.")
            }
            execute(started, sql, inspectStatement(sql)) { readResultSet(it, started) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            PostgresAgentSqlQueryResult(
                elapsedMillis = started.elapsedNow().inWholeMilliseconds,
                error = if (error is SqlRejection) PostgresAgentSqlDiagnostic(error.code, error.message)
                else postgresAgentSqlDiagnostic(error, database.secrets),
            )
        }
    }

    private suspend fun <T : Any> execute(
        started: TimeMark,
        sql: String,
        calls: Set<String>,
        read: (ResultSet) -> T,
    ): T = withContext(Dispatchers.Default) {
        val pool = database.readOnlyDataSource ?: throw SqlRejection(
            PostgresAgentSqlError.UNAVAILABLE, "The read-only PostgreSQL pool (kodex_sql_ro) is not configured.",
        )
        val deadline = started + deadlineMillis.milliseconds
        // Keep the wall-clock watchdog independent of the caller's clock and the bounded JDBC pool.
        withTimeoutOrNull(-deadline.elapsedNow()) {
            supervisorScope {
                val active = AtomicReference<Statement?>()
                val worker = async(dispatcher) {
                    withConnection(pool) { conn ->
                        val remaining = (-deadline.elapsedNow()).inWholeMilliseconds
                        if (remaining <= 0) deadlineExceeded()
                        conn.createStatement().use { setup ->
                            active.set(setup)
                            setup.execute("SET LOCAL TRANSACTION READ ONLY")
                            setup.execute("SET LOCAL statement_timeout = '${remaining}ms'")
                            setup.execute("SET LOCAL lock_timeout = '${PostgresAgentSqlLockTimeoutMillis}ms'")
                            setup.execute("SET LOCAL idle_in_transaction_session_timeout = '${PostgresAgentSqlIdleInTransactionTimeoutMillis}ms'")
                        }
                        conn.prepareStatement(CheckReadOnlySql).use { guard ->
                            active.set(guard)
                            currentCoroutineContext().ensureActive()
                            guard.setString(1, pool.username)
                            guard.setArray(2, conn.createArrayOf("text", calls.toTypedArray()))
                            guard.setString(3, database.config.schema)
                            guard.setArray(4, conn.createArrayOf("text", PrivateRelations))
                            guard.executeQuery().use { rs ->
                                if (!rs.next() || !rs.getBoolean(1)) denied()
                            }
                        }
                        conn.prepareStatement(sql).use { statement ->
                            active.set(statement)
                            currentCoroutineContext().ensureActive()
                            statement.fetchSize = fetchSize
                            if (!statement.execute()) invalidStatement()
                            statement.resultSet.use(read)
                        }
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
                if (evict || !currentCoroutineContext().isActive || !cleanup("roll back transaction") { conn.rollback() }) {
                    cleanup("evict connection") { pool.evictConnection(conn) }
                }
                cleanup("close connection") { conn.close() }
            }
        }
    }

    private inline fun cleanup(operation: String, block: () -> Unit): Boolean =
        runCatching(block).onFailure {
            AgentSqlLogger.warn { "PostgreSQL agent SQL could not $operation: ${postgresAgentSqlDiagnostic(it, database.secrets).message}" }
        }.isSuccess

    private fun readResultSet(rs: ResultSet, started: TimeMark): PostgresAgentSqlQueryResult {
        val meta = rs.metaData
        val columns = (1..meta.columnCount).map { meta.getColumnLabel(it) }
        val timestamps = BooleanArray(columns.size) {
            meta.getColumnType(it + 1) == Types.TIMESTAMP_WITH_TIMEZONE || meta.getColumnTypeName(it + 1) == "timestamptz"
        }
        val framing = PostgresAgentSqlResultJson.encodeToString(
            PostgresAgentSqlQueryResult.serializer(),
            PostgresAgentSqlQueryResult(deadlineMillis, columns, emptyList(), false),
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
                rowSize += PostgresAgentSqlResultJson.encodeToString(JsonElement.serializer(), cell).encodeToByteArray().size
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
        return PostgresAgentSqlQueryResult(started.elapsedNow().inWholeMilliseconds, columns, rows, truncated)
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
                if (raw.size > maxCellBytes) tooLarge()
                tagged("blob", "base64", Base64.Default.encode(raw))
            }
            else -> {
                val text = raw.toString()
                if (text.length > maxCellBytes || text.encodeToByteArray().size > maxCellBytes) tooLarge()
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
    return PostgresAgentSqlDiagnostic(code, message)
}

private fun deadlineExceeded(): Nothing = throw SqlRejection(PostgresAgentSqlError.TIMEOUT, "Query deadline exceeded.")
private fun denied(): Nothing = throw SqlRejection(PostgresAgentSqlError.DENIED, "Outside the public read-only SQL model.")
private fun invalidStatement(): Nothing = throw SqlRejection(PostgresAgentSqlError.INVALID_INPUT, "Pass one valid read-only SQL statement.")
private fun tooLarge(): Nothing = throw SqlRejection(PostgresAgentSqlError.VALUE_TOO_LARGE, "A cell or row exceeds the result allowance.")

// Read-only transactions still allow session settings, notifications and advisory locks. Check the
// actual login and executable routines in this transaction; relation access remains PostgreSQL's ACL.
private val PrivateRelations = (CorePrivateTables + "schema_version").toTypedArray()
private const val CheckReadOnlySql = """
    SELECT current_user = session_user AND current_user = ?
       AND current_setting('default_transaction_read_only') = 'on'
       AND current_setting('transaction_read_only') = 'on'
       AND current_setting('standard_conforming_strings') = 'on'
       AND NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls)
       AND NOT EXISTS (SELECT FROM pg_catalog.pg_auth_members WHERE member = r.oid)
       AND NOT EXISTS (
           SELECT FROM pg_catalog.pg_proc p WHERE p.proname = ANY (?::name[])
             AND ((p.pronamespace <> 'pg_catalog'::regnamespace AND NOT (
                     p.pronamespace = current_schema()::regnamespace AND p.oid IN (
                         'agent_history_position(integer,bigint)'::regprocedure,
                         'agent_history_frontier(integer,bigint)'::regprocedure,
                         'is_public_agent_commit(text,jsonb)'::regprocedure))) OR p.prosecdef OR
                 (p.provolatile = 'v' AND p.proname NOT IN
                     ('pg_sleep', 'pg_sleep_for', 'pg_sleep_until', 'clock_timestamp', 'timeofday',
                      'random', 'gen_random_uuid', 'pg_backend_pid')))
             AND has_function_privilege(p.oid, 'EXECUTE')
       )
       AND current_schema() = ? AND NOT has_schema_privilege(current_schema(), 'CREATE')
       AND pg_catalog.row_security_active('agent_commits'::regclass)
       AND NOT pg_catalog.has_table_privilege('agent_commits'::regclass, 'INSERT')
       AND NOT EXISTS (
           SELECT FROM pg_catalog.pg_class c
           WHERE c.relnamespace = current_schema()::regnamespace
             AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
             AND (c.relname = ANY (?::name[]) OR starts_with(c.relname::text, 'cloud_'))
             AND (has_table_privilege(c.oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER' ||
                    CASE WHEN current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END)
                  OR has_any_column_privilege(c.oid, 'SELECT,INSERT,UPDATE,REFERENCES'))
       )
    FROM pg_catalog.pg_roles r WHERE rolname = current_user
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
            c == '"' || (c != '$' && Parser.isIdentifierStartChar(c)) -> {
                if (c == '"') {
                    i = Parser.parseDoubleQuotes(chars, i) + 1
                    if (i > chars.size) invalidStatement()
                    identifier = sql.substring(start + 1, i - 1).replace("\"\"", "\"")
                } else {
                    i++
                    while (i < chars.size && Parser.isIdentifierContChar(chars[i])) i++
                    identifier = sql.substring(start, i).lowercase()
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

private const val CatalogSql = """
    SELECT c.relname, c.relkind IN ('v', 'm'), a.attname,
           CASE WHEN a.atttypid = 'timestamptz'::regtype THEN 'TIMESTAMPTZ'
                ELSE upper(pg_catalog.format_type(a.atttypid, a.atttypmod)) END,
           NOT a.attnotnull,
           array_position(pk.conkey, a.attnum),
           CASE WHEN row_number() OVER (PARTITION BY c.oid ORDER BY a.attnum) = 1 THEN ARRAY(
               SELECT pg_catalog.pg_get_indexdef(i.indexrelid)
               FROM pg_catalog.pg_index i
               WHERE i.indrelid = c.oid AND NOT i.indisprimary ORDER BY 1
           ) END
    FROM pg_catalog.pg_class c
    JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
    LEFT JOIN pg_catalog.pg_constraint pk ON pk.conrelid = c.oid AND pk.contype = 'p'
    WHERE c.relnamespace = current_schema()::regnamespace AND c.relkind IN ('r', 'p', 'v', 'm')
      AND has_table_privilege(c.oid, 'SELECT')
    ORDER BY c.relname, a.attnum
"""

private fun schemaFromCatalog(rs: ResultSet): PostgresAgentSqlSchemaResult {
    val relations = buildList<PostgresAgentSqlRelation> {
        var more = rs.next()
        while (more) {
            val name = rs.getString(1)
            if (name in CorePrivateTables || name == "schema_version") denied()
            val derived = rs.getBoolean(2)
            val indices = (rs.getArray(7)?.array as? Array<*>)?.map { it.toString() }.orEmpty()
            val columns = mutableListOf<PostgresAgentSqlColumn>()
            val keys = sortedMapOf<Int, String>()
            do {
                val column = rs.getString(3)
                columns.add(PostgresAgentSqlColumn(column, rs.getString(4), rs.getBoolean(5)))
                rs.getInt(6).takeIf { !rs.wasNull() }?.let { keys[it] = column }
                more = rs.next()
            } while (more && rs.getString(1) == name)
            add(PostgresAgentSqlRelation(name, derived, columns, keys.values.toList(), indices))
        }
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

private val SchemaGuide = PostgresAgentSqlSchemaResult(
    relations = emptyList(),
    functions = listOf(
        "avg", "coalesce", "count", "jsonb_array_elements", "jsonb_array_length", "jsonb_extract_path_text",
        *ReadOnlyFunctions.map { it.substringBefore('(') }.toTypedArray(),
        "max", "min", "round", "sum",
    ),
    payloadPaths = io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType.entries.associate {
        it.wireName to listOf("$.type")
    } + mapOf(
        "Snapshot.LlmSettings" to listOf("$.cwd.environmentId", "$.cwd.path", "$.runner.type", "$.runner.providerConfig"),
        "Snapshot.AskUser" to listOf("$.entries[*].ask_id", "$.entries[*].answer"),
        "Snapshot.PendingTools" to listOf("$.items[*].type", "$.items[*].call_id"),
        "Continuation" to listOf("$.type", "$.reason", "$.historyUpperBound", "$.lastDispatchedCommitIndex"),
        "IndexEvent.NoSteer.ProgressNote" to listOf("$.message", "$.todo", "$.todo[*].step", "$.todo[*].status", "$.system_notice"),
        "Work.Event.TerminalExited" to listOf("$.session_id", "$.exit_code"),
        "IndexEvent.Steer.SubagentAsk" to listOf("$.child_agent_id", "$.ask_id", "$.expected_epoch"),
        "Log.ProviderRequest.Response" to listOf("$.total_tokens", "$.output_tokens", "$.elapsed_ns", "$.ttft_ns", "$.retries") + responsesPaths,
        "Log.Other.ResponsesObservation" to responsesPaths,
    ),
    examples = listOf(
        PostgresAgentSqlExample(
            title = "Recently updated sessions (Responses and ACP)",
            sql = "SELECT root_agent_id, cwd_environment, cwd_path, provider_config, name, session_type, frontier_is_error, updated_at FROM session_catalog_view " +
                "WHERE archived_at IS NULL ORDER BY updated_at DESC NULLS LAST, root_agent_id DESC LIMIT 30",
        ),
        PostgresAgentSqlExample(
            title = "Turn and revert clocks for Agent 12",
            sql = "SELECT agent_id, turn_clock, revert_clock FROM agents WHERE agent_id = 12",
        ),
        PostgresAgentSqlExample(
            title = "Timeline previews for Agent 12 (up to 10 older index groups before 42)",
            sql = "SELECT agent_id, commit_index, part_index, commit_type, created_at, payload_bytes, preview FROM agent_timeline_preview_view " +
                "WHERE agent_id = 12 AND commit_index IN (SELECT DISTINCT commit_index FROM agent_commits " +
                "WHERE agent_id = 12 AND commit_index < 42 ORDER BY commit_index DESC LIMIT 10) ORDER BY commit_index DESC, part_index DESC",
        ),
        PostgresAgentSqlExample(
            title = "Next page of timeline row keys for Agent 12 (after cursor index 42, part_index 1)",
            sql = "SELECT commit_index, part_index, commit_type, created_at FROM agent_commits " +
                "WHERE agent_id = 12 AND (commit_index, part_index) < (42, 1) ORDER BY commit_index DESC, part_index DESC LIMIT 30",
        ),
        PostgresAgentSqlExample(
            title = "Full payload for a selected timeline row (subject to the cell size limit)",
            sql = "SELECT payload FROM agent_commits WHERE agent_id = 12 AND commit_index = 42 AND part_index = 1",
        ),
        PostgresAgentSqlExample(
            title = "Progress notes and todo lists for Agent 12",
            sql = "SELECT commit_index, part_index, payload->>'message' AS message, payload->'todo' AS todo FROM agent_commits " +
                "WHERE agent_id = 12 AND commit_type = 'IndexEvent.NoSteer' AND payload->>'type' = 'IndexEvent.NoSteer.ProgressNote' " +
                "ORDER BY commit_index DESC, part_index DESC LIMIT 30",
        ),
        PostgresAgentSqlExample(
            title = "Recent terminal exits for Agent 12",
            sql = "SELECT commit_index, part_index, payload->>'session_id' AS terminal_id, " +
                "payload->>'exit_code' AS exit_code FROM agent_commits " +
                "WHERE agent_id = 12 AND commit_type = 'Work.Event' AND payload->>'type' = 'Work.Event.TerminalExited' " +
                "ORDER BY commit_index DESC, part_index DESC LIMIT 30",
        ),
        PostgresAgentSqlExample(
            title = "First progress and generation interval (can overlap) for Agent 12",
            sql = "SELECT commit_index, part_index, payload->>'ttft_ns' AS ttft_ns, " +
                "payload->>'elapsed_ns' AS elapsed_ns, " +
                "payload->>'total_tokens' AS total_tokens FROM agent_commits " +
                "WHERE agent_id = 12 AND commit_type = 'Log.ProviderRequest' AND payload->>'type' = 'Log.ProviderRequest.Response' " +
                "ORDER BY commit_index DESC, part_index DESC LIMIT 30",
        ),
        PostgresAgentSqlExample(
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
        PostgresAgentSqlExample(
            title = "Recent continuation changes, retries, and execution errors for Agent 12",
            sql = "SELECT commit_index, part_index, commit_type, created_at FROM agent_commits " +
                "WHERE agent_id = 12 AND (commit_type IN ('Continuation','Completed.Failure') OR payload->>'type' = 'Log.Other.Retry') " +
                "ORDER BY commit_index DESC, part_index DESC LIMIT 30",
        ),
    ),
)
