@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import org.sqlite.JDBC as SqliteJdbcDriver
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteOpenMode
import java.io.File
import java.io.FileInputStream
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import kotlin.time.Instant

private const val KodexSqliteApplicationId: Long = 0x4B445830L
private const val SupportedSqliteUserVersion: Long = 5L
private val SqliteMagicHeader: ByteArray = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

private val RequiredSqliteTables: Set<String> = setOf(
    "sessions",
    "agents",
    "agent_commits",
    "session_catalog_view",
    "schedules",
)

private val RequiredSqliteColumns: Map<String, Set<String>> = mapOf(
    "sessions" to setOf("session_id"),
    "agents" to setOf("agent_id", "session_id", "parent_agent_id", "completed", "cache_nonce"),
    "agent_commits" to setOf("agent_id", "type", "index", "payload_json", "created_at"),
    "session_catalog_view" to setOf("root_agent_id", "name", "cwd", "created_at", "updated_at"),
    "schedules" to setOf(
        "schedule_id",
        "agent_id",
        "trigger_at_epoch_seconds",
        "trigger_at_nanoseconds",
        "cron",
        "description",
        "created_at",
    ),
)

private val OptionalSessionGroupsColumns: Set<String> = setOf("cwd_key", "cwd", "group_nonce")

internal data class SqliteSchemaInfo(
    val hasSessionGroups: Boolean,
    val hasSqliteSequence: Boolean,
)

internal data class RawSqliteAgent(
    val agentId: Int,
    val sessionId: Int,
    val parentAgentId: Int?,
    val completed: Boolean,
    val cacheNonce: Long,
)

internal data class SqliteSequenceWatermarks(
    val agentsSeq: Long?,
    val schedulesSeq: Long?,
)

internal inline fun <T> withReadOnlySqliteSource(
    sqliteDbPath: String,
    block: (sqlite: Connection, schema: SqliteSchemaInfo) -> T,
): T {
    val sourceFile = File(sqliteDbPath)
    if (!sourceFile.exists() || !sourceFile.isFile || !sourceFile.canRead()) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.INVALID_SOURCE,
            message = "SQLite source file does not exist or is not readable: $sqliteDbPath",
        )
    }
    if (sourceFile.length() < 100L) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.INVALID_SOURCE,
            message = "SQLite source file is too small to be a valid SQLite 3 database: $sqliteDbPath",
        )
    }
    val headerBytes = ByteArray(SqliteMagicHeader.size)
    val bytesRead = FileInputStream(sourceFile).use { it.read(headerBytes) }
    if (bytesRead != SqliteMagicHeader.size || !headerBytes.contentEquals(SqliteMagicHeader)) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.INVALID_SOURCE,
            message = "Source file does not have a valid SQLite 3 header: $sqliteDbPath",
        )
    }

    val uri = buildReadOnlySqliteUri(sourceFile)
    val sqliteConfig = SQLiteConfig().apply {
        setReadOnly(true)
        setOpenMode(SQLiteOpenMode.READONLY)
        setOpenMode(SQLiteOpenMode.OPEN_URI)
    }
    val conn: Connection = try {
        SqliteJdbcDriver().connect(uri, sqliteConfig.toProperties())
            ?: throw SqliteImportException(
                code = SqliteImportErrorCode.INVALID_SOURCE,
                message = "sqlite-jdbc refused to open read-only URI for: $sqliteDbPath",
            )
    } catch (error: SqliteImportException) {
        throw error
    } catch (error: SQLException) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.INVALID_SOURCE,
            message = "Failed to open SQLite source read-only: ${error.message}",
            cause = error,
        )
    }

    return conn.use { sqlite ->
        try {
            val schema = inspectSqliteV5Schema(sqlite)
            block(sqlite, schema)
        } catch (error: SqliteImportException) {
            throw error
        } catch (error: SQLException) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.INVALID_SOURCE,
                message = "Error reading SQLite source database: ${error.message}",
                cause = error,
            )
        }
    }
}

private fun inspectSqliteV5Schema(sqlite: Connection): SqliteSchemaInfo {
    sqlite.createStatement().use { stmt ->
        stmt.execute("PRAGMA query_only = ON")
    }
    val appId = querySingleLong(sqlite, "PRAGMA main.application_id")
    if (appId != KodexSqliteApplicationId) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.INVALID_SOURCE,
            message = "Unrecognized SQLite application_id: expected 0x4B445830 ($KodexSqliteApplicationId), found $appId.",
        )
    }
    val userVersion = querySingleLong(sqlite, "PRAGMA main.user_version")
    if (userVersion != SupportedSqliteUserVersion) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.UNSUPPORTED_SOURCE_VERSION,
            message = "Unsupported Kodex SQLite user_version: expected $SupportedSqliteUserVersion, found $userVersion.",
        )
    }

    val tableNames = queryTableNames(sqlite)
    val missingTables = RequiredSqliteTables - tableNames
    if (missingTables.isNotEmpty()) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.INVALID_SOURCE,
            message = "Missing required SQLite v5 tables: ${missingTables.sorted()}.",
        )
    }
    for ((table, expectedCols) in RequiredSqliteColumns) {
        val actualCols = queryTableColumns(sqlite, table)
        val missingCols = expectedCols - actualCols
        if (missingCols.isNotEmpty()) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.INVALID_SOURCE,
                message = "SQLite v5 table '$table' is missing required columns: ${missingCols.sorted()}.",
            )
        }
    }

    val hasSessionGroups = "session_groups" in tableNames
    if (hasSessionGroups) {
        val actualGroupCols = queryTableColumns(sqlite, "session_groups")
        val missingGroupCols = OptionalSessionGroupsColumns - actualGroupCols
        if (missingGroupCols.isNotEmpty()) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.INVALID_SOURCE,
                message = "SQLite v5 table 'session_groups' is missing required columns: ${missingGroupCols.sorted()}.",
            )
        }
    }
    return SqliteSchemaInfo(
        hasSessionGroups = hasSessionGroups,
        hasSqliteSequence = "sqlite_sequence" in tableNames,
    )
}

internal fun readSqliteSessions(sqlite: Connection): LinkedHashSet<Int> {
    val sessionIds = LinkedHashSet<Int>()
    sqlite.prepareStatement("SELECT session_id FROM sessions ORDER BY session_id ASC").use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val sessionId = readNonNegativeInt(rs, 1, "sessions.session_id")
                if (!sessionIds.add(sessionId)) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Duplicate session_id $sessionId in sessions table.",
                    )
                }
            }
        }
    }
    return sessionIds
}

internal fun readSqliteAgents(sqlite: Connection, sessionIds: Set<Int>): LinkedHashMap<Int, RawSqliteAgent> {
    val rawAgentsById = LinkedHashMap<Int, RawSqliteAgent>()
    sqlite.prepareStatement(
        "SELECT agent_id, session_id, parent_agent_id, completed, cache_nonce FROM agents ORDER BY agent_id ASC",
    ).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val agentId = readNonNegativeInt(rs, 1, "agents.agent_id")
                val sessionId = readNonNegativeInt(rs, 2, "agents.session_id (agent_id=$agentId)")
                val parentAgentId = readNullableNonNegativeInt(rs, 3, "agents.parent_agent_id (agent_id=$agentId)")
                val completedLong = readRequiredLong(rs, 4, "agents.completed (agent_id=$agentId)")
                if (completedLong != 0L && completedLong != 1L) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Invalid agents.completed value $completedLong for agent_id=$agentId; expected 0 or 1.",
                    )
                }
                val cacheNonce = readRequiredLong(rs, 5, "agents.cache_nonce (agent_id=$agentId)")
                if (cacheNonce < 1L) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Invalid agents.cache_nonce value $cacheNonce for agent_id=$agentId; expected >= 1.",
                    )
                }
                if (sessionId !in sessionIds) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Orphan agent $agentId references missing session_id $sessionId.",
                    )
                }
                if (parentAgentId != null && parentAgentId == agentId) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Self-referential parent_agent_id cycle detected on agent $agentId.",
                    )
                }
                rawAgentsById[agentId] = RawSqliteAgent(
                    agentId = agentId,
                    sessionId = sessionId,
                    parentAgentId = parentAgentId,
                    completed = completedLong != 0L,
                    cacheNonce = cacheNonce,
                )
            }
        }
    }
    return rawAgentsById
}

/**
 * Streams `agent_commits` header metadata without materializing `payload_json` strings into JVM heap.
 */
internal inline fun streamSqliteCommitHeaders(
    sqlite: Connection,
    onHeader: (agentId: Int, legacyType: String?, commitIndex: Int, payloadIsNull: Boolean, createdAtRaw: String?) -> Unit,
) {
    sqlite.prepareStatement(
        """SELECT agent_id, type, "index", (payload_json IS NULL), created_at FROM agent_commits ORDER BY agent_id ASC, "index" ASC, type ASC""",
    ).use { stmt ->
        stmt.fetchSize = 500
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val agentId = readNonNegativeInt(rs, 1, "agent_commits.agent_id")
                val legacyType = rs.getString(2)
                val commitIndex = readNonNegativeInt(
                    rs,
                    3,
                    "agent_commits.index (agent_id=$agentId, type=${legacyType ?: "NULL"})",
                )
                val payloadIsNull = rs.getInt(4) != 0
                val createdAtRaw = rs.getString(5)
                onHeader(agentId, legacyType, commitIndex, payloadIsNull, createdAtRaw)
            }
        }
    }
}

/**
 * Streams `agent_commits` rows with `payload_json` in bounded chunks of [chunkSize] rows so heap
 * usage never scales with the total number or cumulative size of historical commit payloads.
 */
internal inline fun <R : Any> streamSqliteCommitChunks(
    sqlite: Connection,
    chunkSize: Int,
    transformRow: (agentId: Int, legacyType: String?, commitIndex: Int, payloadJson: String?, createdAtRaw: String?) -> R?,
    onChunk: (List<R>) -> Unit,
) {
    val buffer = ArrayList<R>(chunkSize)
    sqlite.prepareStatement(
        """SELECT agent_id, type, "index", payload_json, created_at FROM agent_commits ORDER BY agent_id ASC, "index" ASC, type ASC""",
    ).use { stmt ->
        stmt.fetchSize = chunkSize
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val agentId = readNonNegativeInt(rs, 1, "agent_commits.agent_id")
                val legacyType = rs.getString(2)
                val commitIndex = readNonNegativeInt(
                    rs,
                    3,
                    "agent_commits.index (agent_id=$agentId, type=${legacyType ?: "NULL"})",
                )
                val payloadJson = rs.getString(4)
                val createdAtRaw = rs.getString(5)
                val transformed = transformRow(agentId, legacyType, commitIndex, payloadJson, createdAtRaw)
                if (transformed != null) {
                    buffer.add(transformed)
                    if (buffer.size >= chunkSize) {
                        onChunk(buffer)
                        buffer.clear()
                    }
                }
            }
        }
    }
    if (buffer.isNotEmpty()) {
        onChunk(buffer)
        buffer.clear()
    }
}

internal fun readSqliteSequences(sqlite: Connection, hasSqliteSequence: Boolean): SqliteSequenceWatermarks {
    if (!hasSqliteSequence) return SqliteSequenceWatermarks(null, null)
    var sqliteAgentsSeq: Long? = null
    var sqliteSchedulesSeq: Long? = null
    sqlite.prepareStatement(
        "SELECT name, seq FROM sqlite_sequence WHERE name IN ('agents', 'schedules')",
    ).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val name = rs.getString(1) ?: continue
                val rawSeq = rs.getObject(2) ?: continue
                val seq = (rawSeq as? Number)?.toLong()
                    ?: throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Non-integer sqlite_sequence.seq value '$rawSeq' for table '$name'.",
                    )
                if (seq < 0L) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Negative sqlite_sequence.seq value $seq for table '$name'.",
                    )
                }
                when (name) {
                    "agents" -> sqliteAgentsSeq = seq
                    "schedules" -> sqliteSchedulesSeq = seq
                }
            }
        }
    }
    return SqliteSequenceWatermarks(sqliteAgentsSeq, sqliteSchedulesSeq)
}

private fun buildReadOnlySqliteUri(file: File): String {
    val normalized = file.toPath().toAbsolutePath().normalize().toString().replace('\\', '/')
    val encoded = buildString(normalized.length + 16) {
        for (ch in normalized) {
            when (ch) {
                '%' -> append("%25")
                '?' -> append("%3F")
                '#' -> append("%23")
                ' ' -> append("%20")
                else -> append(ch)
            }
        }
    }
    val prefix = if (encoded.startsWith('/')) "jdbc:sqlite:file:" else "jdbc:sqlite:file:/"
    return "$prefix$encoded?mode=ro"
}

private fun querySingleLong(conn: Connection, sql: String): Long =
    conn.createStatement().use { stmt ->
        stmt.executeQuery(sql).use { rs ->
            if (!rs.next()) {
                throw SqliteImportException(
                    code = SqliteImportErrorCode.INVALID_SOURCE,
                    message = "SQLite query '$sql' returned no rows.",
                )
            }
            rs.getLong(1)
        }
    }

private fun queryTableNames(conn: Connection): Set<String> =
    conn.createStatement().use { stmt ->
        stmt.executeQuery("SELECT name FROM main.sqlite_master WHERE type = 'table'").use { rs ->
            val result = LinkedHashSet<String>()
            while (rs.next()) {
                rs.getString(1)?.let(result::add)
            }
            result
        }
    }

private fun queryTableColumns(conn: Connection, tableName: String): Set<String> {
    val quoted = tableName.replace("'", "''")
    return conn.createStatement().use { stmt ->
        stmt.executeQuery("PRAGMA main.table_info('$quoted')").use { rs ->
            val result = LinkedHashSet<String>()
            while (rs.next()) {
                rs.getString("name")?.let(result::add)
            }
            result
        }
    }
}

internal fun readRequiredLong(rs: ResultSet, colIndex: Int, location: String): Long {
    val raw = rs.getObject(colIndex)
        ?: throw SqliteImportException(
            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
            message = "Null integer value in $location.",
        )
    return when (raw) {
        is Byte, is Short, is Int, is Long -> (raw as Number).toLong()
        else -> throw SqliteImportException(
            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
            message = "Non-integer value '$raw' in $location.",
        )
    }
}

internal fun readNonNegativeInt(rs: ResultSet, colIndex: Int, location: String): Int {
    val value = readRequiredLong(rs, colIndex, location)
    if (value < 0L || value > Int.MAX_VALUE.toLong()) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
            message = "Integer value $value out of non-negative 32-bit range in $location.",
        )
    }
    return value.toInt()
}

internal fun readNullableNonNegativeInt(rs: ResultSet, colIndex: Int, location: String): Int? {
    val raw = rs.getObject(colIndex) ?: return null
    val value = when (raw) {
        is Byte, is Short, is Int, is Long -> (raw as Number).toLong()
        else -> throw SqliteImportException(
            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
            message = "Non-integer value '$raw' in $location.",
        )
    }
    if (value < 0L || value > Int.MAX_VALUE.toLong()) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
            message = "Integer value $value out of non-negative 32-bit range in $location.",
        )
    }
    return value.toInt()
}

internal fun parseIsoTimestamp(raw: String, location: String): Instant = try {
    val parsed = OffsetDateTime.parse(raw.trim()).toInstant()
    Instant.fromEpochSeconds(parsed.epochSecond, parsed.nano)
} catch (error: DateTimeParseException) {
    throw SqliteImportException(
        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
        message = "Invalid ISO-8601 timestamp '$raw' in $location.",
        cause = error,
    )
}
