@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSqlSession
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.sessionGroupCwdKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
private const val BatchChunkSize: Int = 500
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

private val KodexBusinessTables: List<String> = listOf(
    "agents",
    "agent_commits",
    "session_catalog_view",
    "session_groups",
    "schedules",
)

private val KodexBusinessTablesSet: Set<String> = KodexBusinessTables.toSet()

private val AllowedTargetTables: Set<String> = KodexBusinessTablesSet + setOf(
    "cloud_backend_metadata",
    "cloud_environments",
    "cloud_device_tokens",
    "cloud_browser_sessions",
)

/**
 * Exhaustive 32 -> 31 mapping from non-steer `v0.9.x` SQLite v5 `agent_commits.type` wire names
 * to `v0.10.0` [AgentCommitType] values. Legacy `"steer"` rows are skipped cleanly during import
 * because unconsumed steers live exclusively in `TurnStore` (Redis) and are not stored in PostgreSQL.
 */
internal const val LegacyV5SteerCommitType: String = "steer"

internal val LegacyV5CommitTypeMapping: Map<String, AgentCommitType> = mapOf(
    "user_message" to AgentCommitType.UserMessage,
    "assistant_message" to AgentCommitType.AssistantMessageFinal,
    "assistant_message_commentary" to AgentCommitType.AssistantMessageCommentary,
    "assistant_message_final" to AgentCommitType.AssistantMessageFinal,
    "developer_message" to AgentCommitType.DeveloperMessage,
    "agent_message" to AgentCommitType.AgentMessage,
    "event_ask_user" to AgentCommitType.EventAskUser,
    "event_schedule" to AgentCommitType.EventSchedule,
    "event_terminal_exited" to AgentCommitType.EventTerminalExited,
    "event_subagent_created" to AgentCommitType.EventSubagentCreated,
    "event_subagent_completed" to AgentCommitType.EventSubagentCompleted,
    "command_execution_tool_event" to AgentCommitType.ToolCommandExecution,
    "await_event_tool_event" to AgentCommitType.ToolAwaitEvent,
    "patch_tool_event" to AgentCommitType.ToolPatch,
    "read_media_tool_event" to AgentCommitType.ToolReadMedia,
    "json_tool_event" to AgentCommitType.ToolJson,
    "text_tool_event" to AgentCommitType.ToolText,
    "custom_tool_event" to AgentCommitType.ToolCustom,
    "invalid_tool_call" to AgentCommitType.ToolInvalidCall,
    "server_tool_search" to AgentCommitType.ToolServerSearch,
    "hosted_web_search" to AgentCommitType.ToolHostedWebSearch,
    "hosted_image_generation" to AgentCommitType.ToolHostedImageGeneration,
    "reasoning" to AgentCommitType.Reasoning,
    "plan_update" to AgentCommitType.PlanUpdate,
    "context_compaction" to AgentCommitType.CompactionReplay,
    "llm_request_meta_legacy" to AgentCommitType.LlmRequestMetaLegacy,
    "llm_request_meta_initialization" to AgentCommitType.LlmRequestMetaInitialization,
    "llm_request_meta_compaction" to AgentCommitType.LlmRequestMetaCompaction,
    "llm_request_meta_response" to AgentCommitType.LlmRequestMetaResponse,
    "settings" to AgentCommitType.SettingsSnapshot,
    "unstable" to AgentCommitType.UnstableSnapshot,
    "ask_user" to AgentCommitType.AskUserSnapshot,
)

private data class RawSqliteAgent(
    val agentId: Int,
    val sessionId: Int,
    val parentAgentId: Int?,
    val completed: Boolean,
    val cacheNonce: Long,
)

private data class ValidatedAgentRow(
    val agentId: Int,
    val rootAgentId: Int,
    val parentAgentId: Int?,
    val completed: Boolean,
    val cacheNonce: Long,
    val depth: Int,
)

private data class ValidatedCommitRow(
    val agentId: Int,
    val commitIndex: Int,
    val mappedType: AgentCommitType,
    val createdAt: Instant,
    val payloadJson: String,
)

private data class ValidatedCatalogRow(
    val rootAgentId: Int,
    val name: String?,
    val cwd: String?,
    val createdAt: Instant?,
    val updatedAt: Instant?,
)

private data class ValidatedSessionGroupRow(
    val cwdKey: String,
    val cwd: String?,
    val groupNonce: Long,
)

private data class ValidatedScheduleRow(
    val scheduleId: Long,
    val agentId: Int,
    val triggerAt: Instant,
    val cron: String?,
    val description: String,
    val createdAt: Instant,
)

private data class ValidatedSourceSnapshot(
    val agents: List<ValidatedAgentRow>,
    val rootSessionsCount: Int,
    val commits: List<ValidatedCommitRow>,
    val catalogEntries: List<ValidatedCatalogRow>,
    val sessionGroups: List<ValidatedSessionGroupRow>,
    val schedules: List<ValidatedScheduleRow>,
    val assistantMessagesMerged: Int,
    val skippedSteerRows: Int,
    val expectedFinalAssistantCommitCount: Int,
    val agentIdSequenceWatermark: Long?,
    val scheduleIdSequenceWatermark: Long?,
)

public actual suspend fun importSqliteV5ToPostgres(
    config: SqliteImportConfig,
    database: PostgresDatabase,
): SqliteImportReport = withContext(Dispatchers.IO) {
    // 1. Read and fully validate SQLite v5 source BEFORE modifying PostgreSQL.
    val snapshot = readAndValidateSqliteSource(config.sqliteDbPath)

    // 2. Inspect target schema & initialize if fresh (fail-closed on incompatible/partial targets).
    prepareAndValidateTargetSchema(database)

    // 3. Import everything inside one atomic PostgreSQL transaction with strict empty-target proof.
    val schema = database.config.schema
    val schemaIdent = quotePgIdent(schema)
    try {
        database.transaction { tx ->
            val lockList = KodexBusinessTables.joinToString(", ") { "$schemaIdent.${quotePgIdent(it)}" }
            tx.execute("LOCK TABLE $lockList IN SHARE ROW EXCLUSIVE MODE")

            for (table in KodexBusinessTables) {
                val hasRows = tx.query("SELECT 1 FROM $schemaIdent.${quotePgIdent(table)} LIMIT 1").isNotEmpty()
                if (hasRows) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.TARGET_NOT_EMPTY,
                        message = "Target PostgreSQL table '$schema.$table' is not empty; refusing to overwrite or merge.",
                    )
                }
            }

            tx.execute("SET CONSTRAINTS ALL DEFERRED")

            insertAgentsBatched(tx, schemaIdent, snapshot.agents)
            insertCommitsBatched(tx, schemaIdent, snapshot.commits)
            insertCatalogBatched(tx, schemaIdent, config.environmentId, snapshot.catalogEntries)
            insertSessionGroupsBatched(tx, schemaIdent, config.environmentId, snapshot.sessionGroups)
            insertSchedulesBatched(tx, schemaIdent, snapshot.schedules)

            tx.execute("SET CONSTRAINTS ALL IMMEDIATE")

            val qualifiedAgents = "$schemaIdent.${quotePgIdent("agents")}"
            val agentWatermark = snapshot.agentIdSequenceWatermark
            if (agentWatermark != null) {
                tx.query(
                    "SELECT setval(pg_get_serial_sequence(?, 'agent_id'), ?, true)",
                    listOf(qualifiedAgents, agentWatermark),
                )
            } else {
                tx.query(
                    "SELECT setval(pg_get_serial_sequence(?, 'agent_id'), 1, false)",
                    listOf(qualifiedAgents),
                )
            }

            val qualifiedSchedules = "$schemaIdent.${quotePgIdent("schedules")}"
            val scheduleWatermark = snapshot.scheduleIdSequenceWatermark
            if (scheduleWatermark != null) {
                tx.query(
                    "SELECT setval(pg_get_serial_sequence(?, 'schedule_id'), ?, true)",
                    listOf(qualifiedSchedules, scheduleWatermark),
                )
            } else {
                tx.query(
                    "SELECT setval(pg_get_serial_sequence(?, 'schedule_id'), 1, false)",
                    listOf(qualifiedSchedules),
                )
            }

            verifyImportedCounts(tx, schemaIdent, snapshot)
        }
    } catch (error: SqliteImportException) {
        throw error
    } catch (error: Throwable) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.IMPORT_FAILED,
            message = "PostgreSQL import transaction failed and was rolled back: ${error.message ?: error::class.simpleName}",
            cause = error,
        )
    }

    SqliteImportReport(
        agentsImported = snapshot.agents.size,
        rootSessionsImported = snapshot.rootSessionsCount,
        commitsImported = snapshot.commits.size,
        catalogEntriesImported = snapshot.catalogEntries.size,
        sessionGroupsImported = snapshot.sessionGroups.size,
        schedulesImported = snapshot.schedules.size,
        assistantMessagesMerged = snapshot.assistantMessagesMerged,
        skippedSteerRows = snapshot.skippedSteerRows,
        agentIdSequenceWatermark = snapshot.agentIdSequenceWatermark,
        scheduleIdSequenceWatermark = snapshot.scheduleIdSequenceWatermark,
        environmentId = config.environmentId,
    )
}

internal fun validateSqliteV5Source(sqliteDbPath: String) {
    readAndValidateSqliteSource(sqliteDbPath)
}

private fun readAndValidateSqliteSource(sqliteDbPath: String): ValidatedSourceSnapshot {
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

            val hasSqliteSequence = "sqlite_sequence" in tableNames
            validateAndBuildSnapshot(sqlite, hasSessionGroups = hasSessionGroups, hasSqliteSequence = hasSqliteSequence)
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

private fun validateAndBuildSnapshot(
    sqlite: Connection,
    hasSessionGroups: Boolean,
    hasSqliteSequence: Boolean,
): ValidatedSourceSnapshot {
    // 1. Sessions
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

    // 2. Agents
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

    // Validate exact 1 root agent per session
    val rootBySession = HashMap<Int, Int>(sessionIds.size)
    for (agent in rawAgentsById.values) {
        if (agent.parentAgentId == null) {
            val previousRoot = rootBySession.put(agent.sessionId, agent.agentId)
            if (previousRoot != null) {
                throw SqliteImportException(
                    code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                    message = "Session ${agent.sessionId} has multiple root agents: $previousRoot and ${agent.agentId}.",
                )
            }
        }
    }
    for (sessionId in sessionIds) {
        if (sessionId !in rootBySession) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                message = "Session $sessionId has no root agent (parent_agent_id IS NULL).",
            )
        }
    }

    // Validate parent references, session alignment, acyclicity, and topological depth
    val rootAgentIds = rootBySession.values.toSet()
    val validatedAgents = ArrayList<ValidatedAgentRow>(rawAgentsById.size)
    val depthMemo = HashMap<Int, Pair<Int, Int>>(rawAgentsById.size) // agentId -> (rootAgentId, depth)

    fun resolveRootAndDepth(agentId: Int): Pair<Int, Int> {
        depthMemo[agentId]?.let { return it }
        val path = ArrayList<Int>()
        val visiting = HashSet<Int>()
        var currentId: Int? = agentId
        while (currentId != null) {
            val cached = depthMemo[currentId]
            if (cached != null) {
                var depth = cached.second
                for (i in path.lastIndex downTo 0) {
                    depth++
                    depthMemo[path[i]] = cached.first to depth
                }
                return depthMemo.getValue(agentId)
            }
            if (!visiting.add(currentId)) {
                throw SqliteImportException(
                    code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                    message = "Parent-child cycle detected involving agent $currentId.",
                )
            }
            val current = rawAgentsById[currentId]
                ?: throw SqliteImportException(
                    code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                    message = "Agent references missing parent_agent_id $currentId.",
                )
            path.add(currentId)
            val parentId = current.parentAgentId
            if (parentId == null) {
                val expectedRoot = rootBySession[current.sessionId]
                if (expectedRoot != current.agentId) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Root agent ${current.agentId} does not match session ${current.sessionId} root $expectedRoot.",
                    )
                }
                var depth = 0
                for (i in path.lastIndex downTo 0) {
                    depthMemo[path[i]] = current.agentId to depth
                    depth++
                }
                return depthMemo.getValue(agentId)
            } else {
                val parent = rawAgentsById[parentId]
                    ?: throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Agent ${current.agentId} references missing parent_agent_id $parentId.",
                    )
                if (parent.sessionId != current.sessionId) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Agent ${current.agentId} (session ${current.sessionId}) references parent $parentId in a different session (${parent.sessionId}).",
                    )
                }
                currentId = parentId
            }
        }
        error("Unreachable")
    }

    for (agent in rawAgentsById.values) {
        val (resolvedRootId, depth) = resolveRootAndDepth(agent.agentId)
        val expectedSessionRoot = rootBySession.getValue(agent.sessionId)
        if (resolvedRootId != expectedSessionRoot) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                message = "Agent ${agent.agentId} ancestor root $resolvedRootId does not match session ${agent.sessionId} root $expectedSessionRoot.",
            )
        }
        validatedAgents.add(
            ValidatedAgentRow(
                agentId = agent.agentId,
                rootAgentId = resolvedRootId,
                parentAgentId = agent.parentAgentId,
                completed = agent.completed,
                cacheNonce = agent.cacheNonce,
                depth = depth,
            ),
        )
    }
    validatedAgents.sortWith(compareBy<ValidatedAgentRow> { it.depth }.thenBy { it.agentId })

    // 3. Agent Commits (32 -> 31 mapping + skip legacy "steer" + collision check)
    val validatedCommits = ArrayList<ValidatedCommitRow>()
    val seenCommitKeys = HashSet<Triple<Int, Int, String>>()
    var assistantMessagesMerged = 0
    var skippedSteerRows = 0
    var expectedFinalAssistantCommitCount = 0

    sqlite.prepareStatement(
        """SELECT agent_id, type, "index", payload_json, created_at FROM agent_commits ORDER BY agent_id ASC, "index" ASC, type ASC""",
    ).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val agentId = readNonNegativeInt(rs, 1, "agent_commits.agent_id")
                if (agentId !in rawAgentsById) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Commit references missing agent_id $agentId.",
                    )
                }
                val legacyType = rs.getString(2)
                    ?: throw SqliteImportException(
                        code = SqliteImportErrorCode.UNKNOWN_COMMIT_TYPE,
                        message = "Null agent_commits.type encountered for agent_id=$agentId.",
                    )
                val commitIndex = readNonNegativeInt(rs, 3, "agent_commits.index (agent_id=$agentId, type=$legacyType)")
                if (legacyType == LegacyV5SteerCommitType) {
                    skippedSteerRows++
                    continue
                }
                val mappedType = LegacyV5CommitTypeMapping[legacyType]
                    ?: throw SqliteImportException(
                        code = SqliteImportErrorCode.UNKNOWN_COMMIT_TYPE,
                        message = "Unknown legacy agent_commits.type '$legacyType' for agent_id=$agentId, index=$commitIndex.",
                    )
                if (legacyType == "assistant_message") {
                    assistantMessagesMerged++
                }
                if (mappedType == AgentCommitType.AssistantMessageFinal) {
                    expectedFinalAssistantCommitCount++
                }
                val key = Triple(agentId, commitIndex, mappedType.wireName)
                if (!seenCommitKeys.add(key)) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.COMMIT_TYPE_COLLISION,
                        message = "Commit type collision after mapping to '${mappedType.wireName}' at agent_id=$agentId, index=$commitIndex (legacy type '$legacyType').",
                    )
                }
                val payloadJson = rs.getString(4)
                    ?: throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Null payload_json at agent_id=$agentId, index=$commitIndex, type=$legacyType.",
                    )
                val createdAtRaw = rs.getString(5)
                    ?: throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Null created_at at agent_id=$agentId, index=$commitIndex, type=$legacyType.",
                    )
                val createdAt = parseIsoTimestamp(
                    createdAtRaw,
                    "agent_commits.created_at (agent_id=$agentId, index=$commitIndex, type=$legacyType)",
                )
                validatedCommits.add(
                    ValidatedCommitRow(
                        agentId = agentId,
                        commitIndex = commitIndex,
                        mappedType = mappedType,
                        createdAt = createdAt,
                        payloadJson = payloadJson,
                    ),
                )
            }
        }
    }

    // 4. Session Catalog View
    val validatedCatalog = ArrayList<ValidatedCatalogRow>()
    val seenCatalogRoots = HashSet<Int>()
    sqlite.prepareStatement(
        "SELECT root_agent_id, name, cwd, created_at, updated_at FROM session_catalog_view ORDER BY root_agent_id ASC",
    ).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val rootAgentId = readNonNegativeInt(rs, 1, "session_catalog_view.root_agent_id")
                if (rootAgentId !in rootAgentIds) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "session_catalog_view.root_agent_id $rootAgentId does not refer to an existing root agent.",
                    )
                }
                if (!seenCatalogRoots.add(rootAgentId)) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Duplicate session_catalog_view.root_agent_id $rootAgentId.",
                    )
                }
                val name = rs.getString(2)
                val cwd = rs.getString(3)
                if (cwd != null && cwd.isEmpty()) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Invalid empty string cwd in session_catalog_view for root_agent_id=$rootAgentId; NULL is required for unset cwd.",
                    )
                }
                val createdAt = rs.getString(4)?.let {
                    parseIsoTimestamp(it, "session_catalog_view.created_at (root_agent_id=$rootAgentId)")
                }
                val updatedAt = rs.getString(5)?.let {
                    parseIsoTimestamp(it, "session_catalog_view.updated_at (root_agent_id=$rootAgentId)")
                }
                validatedCatalog.add(
                    ValidatedCatalogRow(
                        rootAgentId = rootAgentId,
                        name = name,
                        cwd = cwd,
                        createdAt = createdAt,
                        updatedAt = updatedAt,
                    ),
                )
            }
        }
    }

    // 5. Session Groups (preserve when present; supplement/derive from session_catalog_view when absent)
    val groupsByKey = LinkedHashMap<String, ValidatedSessionGroupRow>()
    if (hasSessionGroups) {
        val seenNonNullCwds = HashSet<String>()
        sqlite.prepareStatement(
            "SELECT cwd_key, cwd, group_nonce FROM session_groups ORDER BY cwd_key ASC",
        ).use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val cwdKey = rs.getString(1)
                        ?: throw SqliteImportException(
                            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                            message = "Null cwd_key in session_groups.",
                        )
                    val cwd = rs.getString(2)
                    if (cwd != null && cwd.isEmpty()) {
                        throw SqliteImportException(
                            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                            message = "Invalid empty string cwd in session_groups (cwd_key='$cwdKey').",
                        )
                    }
                    val expectedKey = cwd.orEmpty()
                    if (cwdKey != expectedKey) {
                        throw SqliteImportException(
                            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                            message = "Mismatched session_groups cwd_key='$cwdKey' for cwd=${cwd?.let { "'$it'" } ?: "NULL"}.",
                        )
                    }
                    if (cwd != null && !seenNonNullCwds.add(cwd)) {
                        throw SqliteImportException(
                            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                            message = "Duplicate non-null cwd '$cwd' in session_groups.",
                        )
                    }
                    val groupNonce = readRequiredLong(rs, 3, "session_groups.group_nonce (cwd_key='$cwdKey')")
                    if (groupNonce < 1L) {
                        throw SqliteImportException(
                            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                            message = "Invalid session_groups.group_nonce $groupNonce for cwd_key='$cwdKey'; expected >= 1.",
                        )
                    }
                    groupsByKey[cwdKey] = ValidatedSessionGroupRow(
                        cwdKey = cwdKey,
                        cwd = cwd,
                        groupNonce = groupNonce,
                    )
                }
            }
        }
    }
    for (entry in validatedCatalog) {
        val key = entry.cwd.orEmpty()
        if (key !in groupsByKey) {
            groupsByKey[key] = ValidatedSessionGroupRow(
                cwdKey = key,
                cwd = entry.cwd,
                groupNonce = 1L,
            )
        }
    }
    val validatedSessionGroups = groupsByKey.values.sortedBy { it.cwdKey }

    // 6. Schedules
    val validatedSchedules = ArrayList<ValidatedScheduleRow>()
    val seenScheduleIds = HashSet<Long>()
    sqlite.prepareStatement(
        """
        SELECT schedule_id, agent_id, trigger_at_epoch_seconds, trigger_at_nanoseconds, cron, description, created_at
        FROM schedules
        ORDER BY schedule_id ASC
        """.trimIndent(),
    ).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val scheduleId = readRequiredLong(rs, 1, "schedules.schedule_id")
                if (scheduleId < 1L) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Invalid schedules.schedule_id $scheduleId; expected >= 1.",
                    )
                }
                if (!seenScheduleIds.add(scheduleId)) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Duplicate schedules.schedule_id $scheduleId.",
                    )
                }
                val agentId = readNonNegativeInt(rs, 2, "schedules.agent_id (schedule_id=$scheduleId)")
                if (agentId !in rawAgentsById) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Schedule $scheduleId references missing agent_id $agentId.",
                    )
                }
                val triggerSec = readRequiredLong(rs, 3, "schedules.trigger_at_epoch_seconds (schedule_id=$scheduleId)")
                val triggerNano = readRequiredLong(rs, 4, "schedules.trigger_at_nanoseconds (schedule_id=$scheduleId)")
                if (triggerNano !in 0L..999_999_999L) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Invalid schedules.trigger_at_nanoseconds $triggerNano for schedule_id=$scheduleId; expected 0..999999999.",
                    )
                }
                val triggerAt = try {
                    val javaInstant = java.time.Instant.ofEpochSecond(triggerSec, triggerNano)
                    Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
                } catch (error: Exception) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Invalid schedule trigger_at timestamp ($triggerSec, $triggerNano) for schedule_id=$scheduleId.",
                        cause = error,
                    )
                }
                val cron = rs.getString(5)
                val description = rs.getString(6)
                    ?: throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Null description for schedule_id=$scheduleId.",
                    )
                val createdAtRaw = rs.getString(7)
                    ?: throw SqliteImportException(
                        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                        message = "Null created_at for schedule_id=$scheduleId.",
                    )
                val createdAt = parseIsoTimestamp(createdAtRaw, "schedules.created_at (schedule_id=$scheduleId)")
                validatedSchedules.add(
                    ValidatedScheduleRow(
                        scheduleId = scheduleId,
                        agentId = agentId,
                        triggerAt = triggerAt,
                        cron = cron,
                        description = description,
                        createdAt = createdAt,
                    ),
                )
            }
        }
    }

    // 7. SQLite autoincrement watermarks
    var sqliteAgentsSeq: Long? = null
    var sqliteSchedulesSeq: Long? = null
    if (hasSqliteSequence) {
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
    }

    val maxImportedAgentId = validatedAgents.maxOfOrNull { it.agentId.toLong() }
    val agentWatermark = listOfNotNull(maxImportedAgentId, sqliteAgentsSeq).maxOrNull()
    if (agentWatermark != null && agentWatermark > Int.MAX_VALUE.toLong()) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
            message = "Agent ID sequence watermark $agentWatermark exceeds PostgreSQL INTEGER maximum.",
        )
    }
    val maxImportedScheduleId = validatedSchedules.maxOfOrNull { it.scheduleId }
    val scheduleWatermark = listOfNotNull(
        maxImportedScheduleId,
        sqliteSchedulesSeq?.takeIf { it >= 1L },
    ).maxOrNull()

    return ValidatedSourceSnapshot(
        agents = validatedAgents,
        rootSessionsCount = rootBySession.size,
        commits = validatedCommits,
        catalogEntries = validatedCatalog,
        sessionGroups = validatedSessionGroups,
        schedules = validatedSchedules,
        assistantMessagesMerged = assistantMessagesMerged,
        skippedSteerRows = skippedSteerRows,
        expectedFinalAssistantCommitCount = expectedFinalAssistantCommitCount,
        agentIdSequenceWatermark = agentWatermark,
        scheduleIdSequenceWatermark = scheduleWatermark,
    )
}

private fun prepareAndValidateTargetSchema(database: PostgresDatabase) {
    val schema = database.config.schema
    val existingTables = try {
        database.withConnection { conn ->
            conn.query(
                """
                SELECT c.relname
                FROM pg_catalog.pg_class AS c
                JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                WHERE n.nspname = ? AND c.relkind IN ('r', 'p')
                """.trimIndent(),
                listOf(schema),
            ).map { it[0] as String }.toSet()
        }
    } catch (error: Throwable) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.IMPORT_FAILED,
            message = "Failed to inspect PostgreSQL target schema '$schema': ${error.message ?: error::class.simpleName}",
            cause = error,
        )
    }

    val unknownTables = existingTables - AllowedTargetTables
    if (unknownTables.isNotEmpty()) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.INCOMPATIBLE_TARGET,
            message = "Target PostgreSQL schema '$schema' contains unexpected non-Kodex tables: ${unknownTables.sorted()}.",
        )
    }

    val existingBusinessTables = existingTables.intersect(KodexBusinessTablesSet)
    when {
        existingBusinessTables.isEmpty() -> {
            try {
                ensureKodexCloudPostgresSchema(database)
            } catch (error: Throwable) {
                throw SqliteImportException(
                    code = SqliteImportErrorCode.INCOMPATIBLE_TARGET,
                    message = "Failed to initialize Kodex PostgreSQL schema '$schema': ${error.message ?: error::class.simpleName}",
                    cause = error,
                )
            }
        }
        existingBusinessTables == KodexBusinessTablesSet -> {
            try {
                ensureKodexPostgresSchema(database)
                requireKodexPostgresSchema(database)
            } catch (error: Throwable) {
                throw SqliteImportException(
                    code = SqliteImportErrorCode.INCOMPATIBLE_TARGET,
                    message = "Incompatible Kodex PostgreSQL schema '$schema': ${error.message ?: error::class.simpleName}",
                    cause = error,
                )
            }
        }
        else -> {
            val missing = (KodexBusinessTablesSet - existingBusinessTables).sorted()
            throw SqliteImportException(
                code = SqliteImportErrorCode.INCOMPATIBLE_TARGET,
                message = "Target PostgreSQL schema '$schema' contains a partial Kodex schema (present=${existingBusinessTables.sorted()}, missing=$missing).",
            )
        }
    }
}

private fun insertAgentsBatched(
    tx: PostgresSqlSession,
    schemaIdent: String,
    rows: List<ValidatedAgentRow>,
) {
    for (chunk in rows.chunked(BatchChunkSize)) {
        val placeholders = chunk.joinToString(", ") { "(?, ?, ?, ?, ?)" }
        val params = ArrayList<Any?>(chunk.size * 5)
        for (row in chunk) {
            params.add(row.agentId)
            params.add(row.rootAgentId)
            params.add(row.parentAgentId)
            params.add(row.completed)
            params.add(row.cacheNonce)
        }
        tx.execute(
            """
            INSERT INTO $schemaIdent."agents" (agent_id, root_agent_id, parent_agent_id, completed, cache_nonce)
            VALUES $placeholders
            """.trimIndent(),
            params,
        )
    }
}

private fun insertCommitsBatched(
    tx: PostgresSqlSession,
    schemaIdent: String,
    rows: List<ValidatedCommitRow>,
) {
    for (chunk in rows.chunked(BatchChunkSize)) {
        val placeholders = chunk.joinToString(", ") { "(?, ?, ?, ?, ?)" }
        val params = ArrayList<Any?>(chunk.size * 5)
        for (row in chunk) {
            params.add(row.agentId)
            params.add(row.commitIndex)
            params.add(row.mappedType.wireName)
            params.add(row.createdAt)
            params.add(row.payloadJson)
        }
        tx.execute(
            """
            INSERT INTO $schemaIdent."agent_commits" (agent_id, commit_index, type, created_at, payload_json)
            VALUES $placeholders
            """.trimIndent(),
            params,
        )
    }
}

private fun insertCatalogBatched(
    tx: PostgresSqlSession,
    schemaIdent: String,
    environmentId: String,
    rows: List<ValidatedCatalogRow>,
) {
    for (chunk in rows.chunked(BatchChunkSize)) {
        val placeholders = chunk.joinToString(", ") { "(?, ?, ?, ?, ?, ?)" }
        val params = ArrayList<Any?>(chunk.size * 6)
        for (row in chunk) {
            params.add(row.rootAgentId)
            params.add(environmentId)
            params.add(row.name)
            params.add(row.cwd)
            params.add(row.createdAt)
            params.add(row.updatedAt)
        }
        tx.execute(
            """
            INSERT INTO $schemaIdent."session_catalog_view" (root_agent_id, environment_id, name, cwd, created_at, updated_at)
            VALUES $placeholders
            """.trimIndent(),
            params,
        )
    }
}

private fun insertSessionGroupsBatched(
    tx: PostgresSqlSession,
    schemaIdent: String,
    environmentId: String,
    rows: List<ValidatedSessionGroupRow>,
) {
    for (chunk in rows.chunked(BatchChunkSize)) {
        val placeholders = chunk.joinToString(", ") { "(?, ?, ?, ?)" }
        val params = ArrayList<Any?>(chunk.size * 4)
        for (row in chunk) {
            params.add(environmentId)
            params.add(sessionGroupCwdKey(row.cwd))
            params.add(row.cwd)
            params.add(row.groupNonce)
        }
        tx.execute(
            """
            INSERT INTO $schemaIdent."session_groups" (environment_id, cwd_key, cwd, group_nonce)
            VALUES $placeholders
            """.trimIndent(),
            params,
        )
    }
}

private fun insertSchedulesBatched(
    tx: PostgresSqlSession,
    schemaIdent: String,
    rows: List<ValidatedScheduleRow>,
) {
    for (chunk in rows.chunked(BatchChunkSize)) {
        val placeholders = chunk.joinToString(", ") { "(?, ?, ?, ?, ?, ?)" }
        val params = ArrayList<Any?>(chunk.size * 6)
        for (row in chunk) {
            params.add(row.scheduleId)
            params.add(row.agentId)
            params.add(row.triggerAt)
            params.add(row.cron)
            params.add(row.description)
            params.add(row.createdAt)
        }
        tx.execute(
            """
            INSERT INTO $schemaIdent."schedules" (schedule_id, agent_id, trigger_at, cron, description, created_at)
            VALUES $placeholders
            """.trimIndent(),
            params,
        )
    }
}

private fun verifyImportedCounts(
    tx: PostgresSqlSession,
    schemaIdent: String,
    snapshot: ValidatedSourceSnapshot,
) {
    fun assertCount(label: String, sql: String, expected: Int, params: List<Any?> = emptyList()) {
        val actual = (tx.query(sql, params).single()[0] as Number).toInt()
        if (actual != expected) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.VERIFICATION_FAILED,
                message = "Post-import count mismatch for $label: expected $expected, found $actual.",
            )
        }
    }

    assertCount("agents", """SELECT count(*) FROM $schemaIdent."agents"""", snapshot.agents.size)
    assertCount(
        "root agents",
        """SELECT count(*) FROM $schemaIdent."agents" WHERE parent_agent_id IS NULL""",
        snapshot.rootSessionsCount,
    )
    assertCount("agent_commits", """SELECT count(*) FROM $schemaIdent."agent_commits"""", snapshot.commits.size)
    assertCount(
        "assistant_message_final commits",
        """SELECT count(*) FROM $schemaIdent."agent_commits" WHERE type = ?""",
        snapshot.expectedFinalAssistantCommitCount,
        listOf(AgentCommitType.AssistantMessageFinal.wireName),
    )
    assertCount(
        "session_catalog_view",
        """SELECT count(*) FROM $schemaIdent."session_catalog_view"""",
        snapshot.catalogEntries.size,
    )
    assertCount(
        "session_groups",
        """SELECT count(*) FROM $schemaIdent."session_groups"""",
        snapshot.sessionGroups.size,
    )
    assertCount("schedules", """SELECT count(*) FROM $schemaIdent."schedules"""", snapshot.schedules.size)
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

private fun readRequiredLong(rs: ResultSet, colIndex: Int, location: String): Long {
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

private fun readNonNegativeInt(rs: ResultSet, colIndex: Int, location: String): Int {
    val value = readRequiredLong(rs, colIndex, location)
    if (value < 0L || value > Int.MAX_VALUE.toLong()) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
            message = "Integer value $value out of non-negative 32-bit range in $location.",
        )
    }
    return value.toInt()
}

private fun readNullableNonNegativeInt(rs: ResultSet, colIndex: Int, location: String): Int? {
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

private fun parseIsoTimestamp(raw: String, location: String): Instant = try {
    val parsed = OffsetDateTime.parse(raw.trim()).toInstant()
    Instant.fromEpochSeconds(parsed.epochSecond, parsed.nano)
} catch (error: DateTimeParseException) {
    throw SqliteImportException(
        code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
        message = "Invalid ISO-8601 timestamp '$raw' in $location.",
        cause = error,
    )
}

private fun quotePgIdent(identifier: String): String {
    require(identifier.isNotBlank() && '\u0000' !in identifier) {
        "Invalid PostgreSQL identifier: '$identifier'"
    }
    return "\"" + identifier.replace("\"", "\"\"") + "\""
}
