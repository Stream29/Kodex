@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlError
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlQueryResult
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlSchemaResult
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCommandRegistry
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliOption
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliUsage
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.AgentSqlColumn
import io.github.stream29.kodex.rpc.models.AgentSqlDeadlineMillis
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlExample
import io.github.stream29.kodex.rpc.models.AgentSqlInputBytes
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlRelation
import io.github.stream29.kodex.rpc.models.AgentSqlResultBytes
import io.github.stream29.kodex.rpc.models.AgentSqlResultJson
import io.github.stream29.kodex.rpc.models.AgentSqlResultRows
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.server.BackendAgentSqlService
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

internal val AgentSqlPrivateRelations: Set<String> = setOf(
    "event_promises",
    "await_select_groups",
    "pending_event_waiters",
    "pg_wakeup_outbox",
)

private val AllowedLeadingSqlKeywords: Set<String> = setOf(
    "select",
    "with",
    "values",
    "table",
    "explain",
)

private val ForbiddenWriteSqlKeywords: Set<String> = setOf(
    "insert",
    "update",
    "delete",
    "merge",
    "create",
    "drop",
    "alter",
    "truncate",
    "grant",
    "revoke",
    "copy",
    "call",
    "do",
    "set",
    "reset",
    "lock",
    "vacuum",
    "reindex",
    "cluster",
    "begin",
    "commit",
    "rollback",
    "savepoint",
    "discard",
    "listen",
    "notify",
    "prepare",
    "execute",
    "deallocate",
    "comment",
    "security",
)

/**
 * Decoupled server-side port backing `kodex agent sql`.
 *
 * Security invariant:
 * - [hasReadOnlyPool] MUST reflect whether the dedicated read-only DB role pool (`kodex_sql_ro`)
 *   is configured. When false, queries MUST fail with [AgentSqlError.UNAVAILABLE] and NEVER fall
 *   back to any write pool.
 */
internal interface CliAgentSqlBackend {
    val hasReadOnlyPool: Boolean
    suspend fun query(sql: String): AgentSqlQueryResult
    suspend fun schema(): AgentSqlSchemaResult

    companion object {
        /**
         * Wraps a [PostgresDatabase] using ONLY its dedicated read-only pool (`kodex_sql_ro`) via
         * [PostgresAgentSql]. Never falls back to the primary write pool.
         */
        fun fromPostgresDatabase(
            database: PostgresDatabase,
            dispatcher: CoroutineDispatcher = database.ioDispatcher,
        ): CliAgentSqlBackend = PostgresCliAgentSqlBackend(database, dispatcher)

        /**
         * Wraps an existing [BackendAgentSqlService] with an explicit read-only pool availability
         * predicate.
         */
        fun fromService(
            service: BackendAgentSqlService,
            hasReadOnlyPool: () -> Boolean,
        ): CliAgentSqlBackend = object : CliAgentSqlBackend {
            override val hasReadOnlyPool: Boolean get() = hasReadOnlyPool()
            override suspend fun query(sql: String): AgentSqlQueryResult = service.query(sql)
            override suspend fun schema(): AgentSqlSchemaResult = service.schema()
        }
    }
}

/**
 * Registers `kodex agent sql` (`--stdin` / `--schema`) onto [CliCommandRegistry].
 */
internal fun CliCommandRegistry.registerCliAgentSqlCommand(
    backend: CliAgentSqlBackend,
    queryDeadline: Duration = AgentSqlDeadlineMillis.milliseconds,
    outerTimeoutGrace: Duration = 250.milliseconds,
) {
    require(queryDeadline.isPositive() && queryDeadline.isFinite()) {
        "queryDeadline must be positive and finite."
    }
    require(!outerTimeoutGrace.isNegative() && outerTimeoutGrace.isFinite()) {
        "outerTimeoutGrace must be non-negative and finite."
    }

    group("agent", summary = "Inspect and control a specific Agent.")

    command(
        "agent", "sql",
        summary = "Execute bounded read-only SQL or describe the public query model.",
        options = listOf(
            CliOption("--stdin", description = "Read one UTF-8 SQL statement from standard input (maximum 64 KiB)."),
            CliOption("--schema", description = "Print public relations, functions, and query examples without running a query."),
        ),
    ) { args ->
        args.operands(0)
        val useStdin = args.flag("--stdin")
        val useSchema = args.flag("--schema")
        if (useStdin && useSchema) cliUsage("--stdin and --schema are mutually exclusive.")
        if (!useStdin && !useSchema) cliUsage("Specify either --stdin or --schema.")

        if (useSchema) {
            val rawSchema = try {
                backend.schema()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: BusinessRejected) {
                return@command mapSqlBusinessRejection(rejected.code)
            } catch (_: Exception) {
                return@command sqlErrorResult(
                    code = AgentSqlError.UNAVAILABLE,
                    message = "The selected backend did not return an SQL schema.",
                    status = HttpStatusCode.ServiceUnavailable,
                )
            }
            val sanitized = rawSchema.copy(
                relations = rawSchema.relations.filterNot { it.name.lowercase() in AgentSqlPrivateRelations },
            )
            return@command CliResult.Text(
                body = AgentSqlResultJson.encodeToString(AgentSqlSchemaResult.serializer(), sanitized) + "\n",
                exitCode = 0,
            )
        }

        val sql = args.stdin
        if (sql == null ||
            sql.isBlank() ||
            '\u0000' in sql ||
            sql.length > AgentSqlInputBytes ||
            sql.encodeToByteArray().size > AgentSqlInputBytes
        ) {
            return@command sqlErrorResult(
                code = AgentSqlError.INVALID_INPUT,
                message = "Expected a nonempty UTF-8 SQL statement up to 64 KiB.",
            )
        }

        if (!isSingleCliSqlStatement(sql)) {
            return@command sqlErrorResult(
                code = AgentSqlError.INVALID_INPUT,
                message = "Pass one valid read-only SQL statement.",
            )
        }

        if (!backend.hasReadOnlyPool) {
            return@command sqlErrorResult(
                code = AgentSqlError.UNAVAILABLE,
                message = "Read-only PostgreSQL pool (kodex_sql_ro) is not configured on this cloud backend.",
                status = HttpStatusCode.ServiceUnavailable,
            )
        }

        val guardRejection = validateReadOnlySqlGuard(sql)
        if (guardRejection != null) {
            return@command sqlErrorResult(
                code = AgentSqlError.DENIED,
                message = guardRejection,
            )
        }

        val started = TimeSource.Monotonic.markNow()
        val rawResult = try {
            withTimeoutOrNull(queryDeadline + outerTimeoutGrace) {
                backend.query(sql)
            } ?: return@command sqlErrorResult(
                code = AgentSqlError.TIMEOUT,
                message = "Query deadline exceeded (${queryDeadline.inWholeMilliseconds}ms limit).",
                elapsedMillis = started.elapsedNow().inWholeMilliseconds,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            return@command mapSqlBusinessRejection(rejected.code)
        } catch (_: Exception) {
            return@command sqlErrorResult(
                code = AgentSqlError.UNAVAILABLE,
                message = "The selected backend did not return an SQL result.",
                elapsedMillis = started.elapsedNow().inWholeMilliseconds,
                status = HttpStatusCode.ServiceUnavailable,
            )
        }

        val budgeted = enforceAgentSqlResultBudget(rawResult)
        val exitCode = if (budgeted.error == null) 0 else 1
        CliResult.Text(
            body = AgentSqlResultJson.encodeToString(AgentSqlQueryResult.serializer(), budgeted) + "\n",
            exitCode = exitCode,
        )
    }
}

private fun mapSqlBusinessRejection(code: BusinessErrorCode): CliResult.Text = when (code) {
    BusinessErrorCode.FORBIDDEN, BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER ->
        sqlErrorResult(
            code = AgentSqlError.DENIED,
            message = "Agent SQL is not permitted for this caller.",
            status = HttpStatusCode.Forbidden,
        )
    else ->
        sqlErrorResult(
            code = AgentSqlError.UNAVAILABLE,
            message = "Agent SQL request failed (${code.name}).",
            status = HttpStatusCode.fromValue(code.status),
        )
}

private fun sqlErrorResult(
    code: AgentSqlError,
    message: String,
    elapsedMillis: Long = 0L,
    status: HttpStatusCode = HttpStatusCode.OK,
): CliResult.Text {
    val result = AgentSqlQueryResult(
        elapsedMillis = elapsedMillis.coerceAtLeast(0L),
        error = AgentSqlDiagnostic(code = code, message = message),
        engine = "postgresql",
    )
    return CliResult.Text(
        body = AgentSqlResultJson.encodeToString(AgentSqlQueryResult.serializer(), result) + "\n",
        exitCode = 1,
        status = status,
    )
}

/**
 * Defense-in-depth budget enforcer guaranteeing every successful `kodex agent sql` response
 * obeys the 1000-row cap and 1 MiB encoded JSON byte cap with `truncated = true` when clipped.
 */
internal fun enforceAgentSqlResultBudget(
    result: AgentSqlQueryResult,
    maxRows: Int = AgentSqlResultRows,
    maxBytes: Int = AgentSqlResultBytes,
): AgentSqlQueryResult {
    if (result.error != null) return result
    val columns = result.columns ?: return result
    val rows = result.rows ?: return result

    val initiallyTruncated = result.truncated == true || rows.size > maxRows
    val cappedRows = if (rows.size > maxRows) rows.take(maxRows) else rows

    val fullCandidate = result.copy(rows = cappedRows, truncated = initiallyTruncated)
    val fullBytes = AgentSqlResultJson.encodeToString(AgentSqlQueryResult.serializer(), fullCandidate)
        .encodeToByteArray().size
    if (fullBytes <= maxBytes) return fullCandidate

    val framingCandidate = result.copy(rows = emptyList(), truncated = true)
    val framingBytes = AgentSqlResultJson.encodeToString(AgentSqlQueryResult.serializer(), framingCandidate)
        .encodeToByteArray().size
    if (framingBytes > maxBytes) {
        return AgentSqlQueryResult(
            elapsedMillis = result.elapsedMillis,
            error = AgentSqlDiagnostic(
                code = AgentSqlError.VALUE_TOO_LARGE,
                message = "A cell or row exceeds the 1 MiB result allowance.",
            ),
            engine = result.engine,
            queryModelVersion = result.queryModelVersion,
        )
    }

    val kept = ArrayList<List<JsonElement>>(cappedRows.size)
    var used = framingBytes
    for (row in cappedRows) {
        val rowBytes = encodedRowBytes(row)
        val addition = rowBytes + if (kept.isEmpty()) 0 else 1
        if (used + addition > maxBytes) {
            if (kept.isEmpty()) {
                return AgentSqlQueryResult(
                    elapsedMillis = result.elapsedMillis,
                    error = AgentSqlDiagnostic(
                        code = AgentSqlError.VALUE_TOO_LARGE,
                        message = "A cell or row exceeds the 1 MiB result allowance.",
                    ),
                    engine = result.engine,
                    queryModelVersion = result.queryModelVersion,
                )
            }
            break
        }
        kept.add(row)
        used += addition
    }
    return result.copy(rows = kept, truncated = true)
}

private fun encodedRowBytes(row: List<JsonElement>): Int {
    var total = 2 // []
    for (i in row.indices) {
        if (i != 0) total++
        total += AgentSqlResultJson.encodeToString(JsonElement.serializer(), row[i]).encodeToByteArray().size
    }
    return total
}

private data class SqlLexToken(val text: String, val quoted: Boolean)

/**
 * Verifies that [sql] contains exactly one PostgreSQL statement (allowing an optional trailing
 * semicolon and comments), while skipping single-quoted strings (`'...'`, `E'...'`), double-quoted
 * identifiers, dollar-quoted strings (`$tag$...$tag$`), `--` comments, and nested `/* ... */`.
 */
internal fun isSingleCliSqlStatement(sql: String): Boolean {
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
                i = skipBlockComment(sql, i)
            }
            c == ';' -> {
                if (!hasStatementToken || seenSemicolon) return false
                seenSemicolon = true
                i++
            }
            else -> {
                if (seenSemicolon) return false
                hasStatementToken = true
                i = skipSqlAtom(sql, i)
            }
        }
    }
    return hasStatementToken
}

/**
 * Defense-in-depth SQL read-only and private internal table guard layered in front of PostgreSQL's
 * `kodex_sql_ro` role and `SET LOCAL TRANSACTION READ ONLY`.
 *
 * Returns a non-null rejection message if [sql] attempts a mutating statement or references any
 * private internal event/outbox table; returns `null` if permitted to reach the read-only pool.
 */
internal fun validateReadOnlySqlGuard(sql: String): String? {
    val tokens = tokenizeSqlIdentifiersAndKeywords(sql)
    val first = tokens.firstOrNull { !it.quoted }?.text
        ?: return "Pass one valid read-only SQL statement."

    if (first !in AllowedLeadingSqlKeywords) {
        return "Write or administrative SQL statement '$first' is denied; only read-only queries are permitted."
    }

    for (token in tokens) {
        if (!token.quoted && token.text in ForbiddenWriteSqlKeywords) {
            return "Write or administrative SQL keyword '${token.text}' is denied; only read-only queries are permitted."
        }
        if (token.text in AgentSqlPrivateRelations) {
            return "Access to internal relation '${token.text}' is denied; the query is outside the public read-only model."
        }
    }
    return null
}

private fun tokenizeSqlIdentifiersAndKeywords(sql: String): List<SqlLexToken> {
    val tokens = mutableListOf<SqlLexToken>()
    var i = 0
    val n = sql.length
    while (i < n) {
        val c = sql[i]
        when {
            c.isWhitespace() -> i++
            c == '-' && i + 1 < n && sql[i + 1] == '-' -> {
                i += 2
                while (i < n && sql[i] != '\n') i++
            }
            c == '/' && i + 1 < n && sql[i + 1] == '*' -> {
                i = skipBlockComment(sql, i)
            }
            (c == 'E' || c == 'e') && i + 1 < n && sql[i + 1] == '\'' -> {
                i = skipEscapedSingleQuote(sql, i)
            }
            c == '\'' -> {
                i = skipSingleQuote(sql, i)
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
            c == '"' -> {
                val sb = StringBuilder()
                i++
                while (i < n) {
                    if (sql[i] == '"') {
                        if (i + 1 < n && sql[i + 1] == '"') {
                            sb.append('"')
                            i += 2
                        } else {
                            i++
                            break
                        }
                    } else {
                        sb.append(sql[i])
                        i++
                    }
                }
                tokens += SqlLexToken(sb.toString().lowercase(), quoted = true)
            }
            c.isLetter() || c == '_' -> {
                val start = i
                i++
                while (i < n && (sql[i].isLetterOrDigit() || sql[i] == '_' || sql[i] == '$')) i++
                tokens += SqlLexToken(sql.substring(start, i).lowercase(), quoted = false)
            }
            else -> i++
        }
    }
    return tokens
}

private fun skipBlockComment(sql: String, start: Int): Int {
    val n = sql.length
    var i = start + 2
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
    return i
}

private fun skipEscapedSingleQuote(sql: String, start: Int): Int {
    val n = sql.length
    var i = start + 2
    while (i < n) {
        when (sql[i]) {
            '\\' -> i += 2
            '\'' -> if (i + 1 < n && sql[i + 1] == '\'') i += 2 else return i + 1
            else -> i++
        }
    }
    return n
}

private fun skipSingleQuote(sql: String, start: Int): Int {
    val n = sql.length
    var i = start + 1
    while (i < n) {
        if (sql[i] == '\'') {
            if (i + 1 < n && sql[i + 1] == '\'') i += 2 else return i + 1
        } else {
            i++
        }
    }
    return n
}

private fun skipSqlAtom(sql: String, start: Int): Int {
    val n = sql.length
    val c = sql[start]
    return when {
        (c == 'E' || c == 'e') && start + 1 < n && sql[start + 1] == '\'' -> skipEscapedSingleQuote(sql, start)
        c == '\'' -> skipSingleQuote(sql, start)
        c == '"' -> {
            var i = start + 1
            while (i < n) {
                if (sql[i] == '"') {
                    if (i + 1 < n && sql[i + 1] == '"') i += 2 else return i + 1
                } else {
                    i++
                }
            }
            n
        }
        c == '$' -> {
            val tagEnd = parseDollarQuoteTagEnd(sql, start)
            if (tagEnd != -1) {
                val tag = sql.substring(start, tagEnd + 1)
                val close = sql.indexOf(tag, startIndex = tagEnd + 1)
                if (close == -1) n else close + tag.length
            } else {
                start + 1
            }
        }
        else -> start + 1
    }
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

private class PostgresCliAgentSqlBackend(
    private val database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
) : CliAgentSqlBackend {
    private val engine = PostgresAgentSql(database = database, dispatcher = dispatcher)

    override val hasReadOnlyPool: Boolean
        get() = database.hasReadOnlyPool

    override suspend fun query(sql: String): AgentSqlQueryResult {
        if (!database.hasReadOnlyPool) {
            return AgentSqlQueryResult(
                elapsedMillis = 0L,
                error = AgentSqlDiagnostic(
                    code = AgentSqlError.UNAVAILABLE,
                    message = "Read-only PostgreSQL pool (kodex_sql_ro) is not configured on this cloud backend.",
                ),
                engine = "postgresql",
            )
        }
        return engine.query(sql).toRpcResult()
    }

    override suspend fun schema(): AgentSqlSchemaResult = engine.schema().toRpcSchema()
}

private fun PostgresAgentSqlQueryResult.toRpcResult(): AgentSqlQueryResult = AgentSqlQueryResult(
    elapsedMillis = elapsedMillis,
    columns = columns,
    rows = rows,
    truncated = truncated,
    error = error?.let { diag ->
        AgentSqlDiagnostic(
            code = diag.code.toRpcError(),
            message = diag.message,
        )
    },
    engine = engine,
    queryModelVersion = queryModelVersion,
)

private fun PostgresAgentSqlError.toRpcError(): AgentSqlError = when (this) {
    PostgresAgentSqlError.INVALID_INPUT -> AgentSqlError.INVALID_INPUT
    PostgresAgentSqlError.DENIED -> AgentSqlError.DENIED
    PostgresAgentSqlError.BUSY -> AgentSqlError.BUSY
    PostgresAgentSqlError.TIMEOUT -> AgentSqlError.TIMEOUT
    PostgresAgentSqlError.VALUE_TOO_LARGE -> AgentSqlError.VALUE_TOO_LARGE
    PostgresAgentSqlError.UNAVAILABLE -> AgentSqlError.UNAVAILABLE
    PostgresAgentSqlError.QUERY_FAILED -> AgentSqlError.QUERY_FAILED
}

private fun PostgresAgentSqlSchemaResult.toRpcSchema(): AgentSqlSchemaResult = AgentSqlSchemaResult(
    relations = relations.map { rel ->
        AgentSqlRelation(
            name = rel.name,
            derived = rel.derived,
            columns = rel.columns.map { col ->
                AgentSqlColumn(
                    name = col.name,
                    sqliteType = col.postgresType,
                    nullable = col.nullable,
                )
            },
            primaryKey = rel.primaryKey,
            indices = rel.indices,
        )
    },
    functions = functions,
    payloadPaths = payloadPaths,
    examples = examples.map { ex -> AgentSqlExample(title = ex.title, sql = ex.sql) },
    engine = engine,
    queryModelVersion = queryModelVersion,
)
