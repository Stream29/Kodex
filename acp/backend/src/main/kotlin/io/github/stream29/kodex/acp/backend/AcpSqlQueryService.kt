package io.github.stream29.kodex.acp.backend

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.sql.Types
import javax.sql.DataSource

@Serializable
public data class AcpSqlQueryResult(
    public val columns: List<String>,
    public val rows: List<List<JsonElement>>,
    public val truncated: Boolean = false,
)

@Serializable
public data class AcpSqlSchemaInfo(
    public val dialect: String = "postgresql",
    public val version: Int = 1,
    public val allowedTables: List<String> = listOf("acp_configs", "acp_sessions", "acp_session_events", "acp_client_configs"),
    public val description: String = "Isolated read-only SQL query surface for Kodex ACP tables.",
)

/**
 * Isolated read-only SQL query service for `kodex acp sql`.
 *
 * The Cloud route checks the ACP table allowlist before using this service.
 * This runner enforces single-statement read-only transactions and a 1000ms statement_timeout.
 */
public class AcpSqlQueryService(
    private val dataSource: DataSource,
) {
    public fun schema(): AcpSqlSchemaInfo = AcpSqlSchemaInfo()

    public suspend fun query(sql: String): AcpSqlQueryResult = withContext(Dispatchers.IO) {
        val trimmed = sql.trim().trimEnd(';').trim()
        require(trimmed.isNotBlank()) { "SQL query must not be blank." }
        require(trimmed.length <= MaxSqlBytes) { "SQL query exceeds 64 KiB limit." }
        require(!trimmed.contains(';')) { "Only a single SQL statement is permitted." }
        val lower = trimmed.lowercase()
        require(lower.startsWith("select") || lower.startsWith("with")) {
            "Only read-only SELECT / WITH queries are permitted."
        }
        val forbidden = listOf("pg_catalog", "information_schema", "agents", "agent_commits", "session_catalog_view", "schedules")
        for (token in forbidden) {
            require(!Regex("\\b$token\\b").containsMatchIn(lower)) {
                "Table or schema '$token' is not permitted in kodex acp sql."
            }
        }

        dataSource.connection.use { conn ->
            val prevReadOnly = conn.isReadOnly
            val prevAutoCommit = conn.autoCommit
            conn.autoCommit = false
            conn.isReadOnly = true
            try {
                conn.createStatement().use { stmt ->
                    stmt.execute("SET LOCAL statement_timeout = '1000ms'")
                    stmt.execute("SET LOCAL TRANSACTION READ ONLY")
                    stmt.executeQuery(trimmed).use { rs ->
                        val meta = rs.metaData
                        val colCount = meta.columnCount
                        val columns = (1..colCount).map { meta.getColumnLabel(it) }
                        val rows = mutableListOf<List<JsonElement>>()
                        var truncated = false
                        while (rs.next()) {
                            if (rows.size >= MaxRows) {
                                truncated = true
                                break
                            }
                            val row = (1..colCount).map { idx ->
                                val value = rs.getObject(idx)
                                when (value) {
                                    null -> JsonNull
                                    is Boolean -> JsonPrimitive(value)
                                    is Number -> JsonPrimitive(value)
                                    else -> JsonPrimitive(value.toString())
                                }
                            }
                            rows += row
                        }
                        conn.rollback()
                        AcpSqlQueryResult(columns = columns, rows = rows, truncated = truncated)
                    }
                }
            } finally {
                runCatching { conn.rollback() }
                runCatching { conn.isReadOnly = prevReadOnly }
                runCatching { conn.autoCommit = prevAutoCommit }
            }
        }
    }

    private companion object {
        private const val MaxSqlBytes: Int = 64 * 1024
        private const val MaxRows: Int = 1_000
    }
}
