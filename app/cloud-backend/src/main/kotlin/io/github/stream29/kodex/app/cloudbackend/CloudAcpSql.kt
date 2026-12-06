package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpSqlQueryService
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.rpc.models.AgentSqlColumn
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlExample
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlRelation
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import java.io.PrintWriter
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.time.TimeSource

/** Borrows the same configured Hikari pool and search path as the Cloud PostgreSQL store. */
internal class CloudAcpDataSource(private val database: PostgresDatabase) : DataSource {
    override fun getConnection(): Connection = database.exposedDatabase.connector().connection as Connection
    override fun getConnection(username: String?, password: String?): Connection = throw SQLFeatureNotSupportedException()
    override fun getLogWriter(): PrintWriter? = null
    override fun setLogWriter(out: PrintWriter?) { throw SQLFeatureNotSupportedException() }
    override fun getLoginTimeout(): Int = 0
    override fun setLoginTimeout(seconds: Int) { throw SQLFeatureNotSupportedException() }
    override fun getParentLogger(): Logger = throw SQLFeatureNotSupportedException()
    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this)
    override fun <T> unwrap(iface: Class<T>): T =
        if (isWrapperFor(iface)) iface.cast(this) else throw SQLException("Unsupported data source interface")
}

private fun relation(name: String, key: List<String>, vararg columns: Pair<String, String>) = AgentSqlRelation(
    name = name,
    derived = false,
    columns = columns.map { (column, type) -> AgentSqlColumn(column, type.removeSuffix("?"), type.endsWith('?')) },
    primaryKey = key,
    indices = emptyList(),
)

internal val CloudAcpSqlSchema = AgentSqlSchemaResult(
    relations = listOf(
        relation("acp_configs", listOf("provider"),
            "provider" to "text", "default_config_json" to "text", "updated_at" to "timestamptz"),
        relation("acp_client_configs", listOf("config_id"),
            "config_id" to "text", "name" to "text", "environment_id" to "text", "command" to "text",
            "args_json" to "text", "defaults_json" to "text", "cached_config_options_json" to "text",
            "updated_at" to "timestamptz"),
        relation("acp_sessions", listOf("acp_session_id"),
            "acp_session_id" to "integer", "environment_id" to "text", "external_session_id" to "text",
            "provider" to "text", "cwd" to "text", "title" to "text", "archived" to "boolean",
            "last_config_json" to "text", "last_usage_json" to "text?", "created_at" to "timestamptz",
            "updated_at" to "timestamptz", "client_config_id" to "text?", "client_launch_json" to "text?",
            "client_external_session_id" to "text?"),
        relation("acp_session_commits", listOf("acp_session_id", "commit_index"),
            "acp_session_id" to "integer", "commit_index" to "integer", "type" to "text",
            "created_at" to "timestamptz", "payload_json" to "text"),
    ),
    functions = listOf("avg", "count", "max", "min", "sum"),
    payloadPaths = emptyMap(),
    examples = listOf(
        AgentSqlExample("Recent ACP sessions", "SELECT * FROM acp_sessions ORDER BY updated_at DESC LIMIT 10"),
        AgentSqlExample("Read ACP history", "SELECT commit_index, type, created_at FROM acp_session_commits WHERE acp_session_id = 1 ORDER BY commit_index LIMIT 20"),
    ),
    engine = "postgresql",
)

private val acpSqlTables = CloudAcpSqlSchema.relations.map { it.name }.toSet()
private val acpSqlIdentifiers = CloudAcpSqlSchema.relations.flatMap { rel -> rel.columns.map { it.name } }.toSet()
private val acpSqlKeywords = setOf(
    "select", "distinct", "from", "where", "and", "or", "not", "null", "is", "true", "false", "like", "ilike",
    "in", "between", "order", "by", "asc", "desc", "limit", "offset", "group", "having",
)
private val acpSqlToken = Regex("""[ \t\r\n]+|'[^'\\\x00]*'|[a-zA-Z_][a-zA-Z_0-9]*|[0-9]+(?:\.[0-9]+)?|[(),*<>=!+/%-]""")

/**
 * The low-level SQL runner borrows the application pool, so enforce a fail-closed SELECT subset
 * here. Only ACP relation/column names and the listed built-in aggregates are accepted; no quoted
 * identifiers, namespaces, general function calls, comments, aliases, or utility statements.
 */
internal fun isCloudAcpSelect(sql: String): Boolean {
    if (sql.encodeToByteArray().size > 64 * 1024 || '\\' in sql || "--" in sql || "/*" in sql) return false
    val input = sql.trim().removeSuffix(";").trimEnd()
    val tokens = acpSqlToken.findAll(input).iterator()
    var end = 0
    var first = true
    var afterFrom = false
    var hasRelation = false
    var previousWord: String? = null
    while (tokens.hasNext()) {
        val token = tokens.next()
        if (token.range.first != end) return false
        end = token.range.last + 1
        val word = token.value.lowercase()
        if (word.isBlank()) continue
        if (first && word != "select") return false
        first = false
        if (afterFrom) {
            if (word !in acpSqlTables) return false
            hasRelation = true
        }
        if (word[0] in 'a'..'z' || word[0] == '_') {
            if (word !in acpSqlKeywords && word !in acpSqlIdentifiers && word !in acpSqlTables &&
                word !in CloudAcpSqlSchema.functions
            ) return false
        }
        // No function invocation through an allowed table or column name.
        if (word == "(" && previousWord != null && previousWord !in acpSqlKeywords &&
            previousWord !in CloudAcpSqlSchema.functions
        ) return false
        // Do not allow a parenthesized FROM item or a second relation in the FROM list.
        // Column lists and aggregate arguments may still use commas before FROM.
        if (word == "," && hasRelation) return false
        afterFrom = word == "from"
        previousWord = word.takeIf { it[0] in 'a'..'z' || it[0] == '_' }
    }
    return end == input.length && hasRelation && !afterFrom
}

internal suspend fun runCloudAcpSql(service: AcpSqlQueryService?, sql: String): AgentSqlQueryResult {
    val started = TimeSource.Monotonic.markNow()
    fun failed(code: AgentSqlError, message: String) = AgentSqlQueryResult(
        started.elapsedNow().inWholeMilliseconds, error = AgentSqlDiagnostic(code, message), engine = "postgresql",
    )
    if (!isCloudAcpSelect(sql)) {
        return failed(AgentSqlError.DENIED, "Only SELECT queries over ACP tables and the listed aggregates are allowed.")
    }
    if (service == null) return failed(AgentSqlError.UNAVAILABLE, "ACP SQL requires PostgreSQL.")
    return try {
        val result = service.query(sql)
        AgentSqlQueryResult(
            started.elapsedNow().inWholeMilliseconds, result.columns, result.rows, result.truncated, engine = "postgresql",
        )
    } catch (_: IllegalArgumentException) {
        failed(AgentSqlError.DENIED, "The query is outside the ACP SQL model.")
    } catch (failure: SQLException) {
        when (failure.sqlState) {
            "57014" -> failed(AgentSqlError.TIMEOUT, "ACP SQL query timed out.")
            else -> failed(AgentSqlError.QUERY_FAILED, "PostgreSQL could not complete the ACP query.")
        }
    }
}
