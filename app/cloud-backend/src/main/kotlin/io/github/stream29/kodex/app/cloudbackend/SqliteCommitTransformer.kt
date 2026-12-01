@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import java.sql.Connection
import kotlin.time.Instant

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

internal data class ValidatedAgentRow(
    val agentId: Int,
    val rootAgentId: Int,
    val parentAgentId: Int?,
    val completed: Boolean,
    val cacheNonce: Long,
    val depth: Int,
)

internal data class ValidatedCommitRow(
    val agentId: Int,
    val commitIndex: Int,
    val mappedType: AgentCommitType,
    val createdAt: Instant,
    val payloadJson: String,
)

internal data class ValidatedCatalogRow(
    val rootAgentId: Int,
    val name: String?,
    val cwd: String?,
    val createdAt: Instant?,
    val updatedAt: Instant?,
)

internal data class ValidatedSessionGroupRow(
    val cwdKey: String,
    val cwd: String?,
    val groupNonce: Long,
)

internal data class ValidatedScheduleRow(
    val scheduleId: Long,
    val agentId: Int,
    val triggerAt: Instant,
    val cron: String?,
    val description: String,
    val createdAt: Instant,
)

internal data class CommitStreamStats(
    val commitsCount: Int,
    val assistantMessagesMerged: Int,
    val skippedSteerRows: Int,
    val expectedFinalAssistantCommitCount: Int,
)

internal data class ValidatedSourceMetadata(
    val validAgentIds: Set<Int>,
    val agents: List<ValidatedAgentRow>,
    val rootSessionsCount: Int,
    val catalogEntries: List<ValidatedCatalogRow>,
    val sessionGroups: List<ValidatedSessionGroupRow>,
    val schedules: List<ValidatedScheduleRow>,
    val commitStats: CommitStreamStats,
    val agentIdSequenceWatermark: Long?,
    val scheduleIdSequenceWatermark: Long?,
)

/**
 * Validates and transforms ordered `(agent_id ASC, "index" ASC, type ASC)` SQLite v5 commits in
 * `O(1)` heap memory by tracking mapped types only within the current `(agentId, commitIndex)` group.
 */
internal class SqliteOrderedCommitValidator(
    private val validAgentIds: Set<Int>,
) {
    private var currentAgentId: Int = -1
    private var currentCommitIndex: Int = -1
    private val seenTypesAtCurrentIndex = HashSet<String>(32)

    private var commitsCount: Int = 0
    private var assistantMessagesMerged: Int = 0
    private var skippedSteerRows: Int = 0
    private var expectedFinalAssistantCommitCount: Int = 0

    fun validateHeader(
        agentId: Int,
        legacyType: String?,
        commitIndex: Int,
        payloadIsNull: Boolean,
        createdAtRaw: String?,
    ) {
        validateCommon(agentId, legacyType, commitIndex, payloadIsNull, createdAtRaw)
    }

    fun transformRow(
        agentId: Int,
        legacyType: String?,
        commitIndex: Int,
        payloadJson: String?,
        createdAtRaw: String?,
    ): ValidatedCommitRow? {
        val (mappedType, createdAt) = validateCommon(
            agentId = agentId,
            legacyType = legacyType,
            commitIndex = commitIndex,
            payloadIsNull = payloadJson == null,
            createdAtRaw = createdAtRaw,
        ) ?: return null
        return ValidatedCommitRow(
            agentId = agentId,
            commitIndex = commitIndex,
            mappedType = mappedType,
            createdAt = createdAt,
            payloadJson = checkNotNull(payloadJson),
        )
    }

    fun stats(): CommitStreamStats = CommitStreamStats(
        commitsCount = commitsCount,
        assistantMessagesMerged = assistantMessagesMerged,
        skippedSteerRows = skippedSteerRows,
        expectedFinalAssistantCommitCount = expectedFinalAssistantCommitCount,
    )

    private fun validateCommon(
        agentId: Int,
        legacyType: String?,
        commitIndex: Int,
        payloadIsNull: Boolean,
        createdAtRaw: String?,
    ): Pair<AgentCommitType, Instant>? {
        if (agentId !in validAgentIds) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                message = "Commit references missing agent_id $agentId.",
            )
        }
        if (legacyType == null) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.UNKNOWN_COMMIT_TYPE,
                message = "Null agent_commits.type encountered for agent_id=$agentId.",
            )
        }
        if (agentId < currentAgentId || (agentId == currentAgentId && commitIndex < currentCommitIndex)) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                message = "Out-of-order commit cursor at agent_id=$agentId, index=$commitIndex.",
            )
        }
        if (agentId != currentAgentId || commitIndex != currentCommitIndex) {
            currentAgentId = agentId
            currentCommitIndex = commitIndex
            seenTypesAtCurrentIndex.clear()
        }
        if (legacyType == LegacyV5SteerCommitType) {
            skippedSteerRows++
            return null
        }
        val mappedType = LegacyV5CommitTypeMapping[legacyType]
            ?: throw SqliteImportException(
                code = SqliteImportErrorCode.UNKNOWN_COMMIT_TYPE,
                message = "Unknown legacy agent_commits.type '$legacyType' for agent_id=$agentId, index=$commitIndex.",
            )
        if (!seenTypesAtCurrentIndex.add(mappedType.wireName)) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.COMMIT_TYPE_COLLISION,
                message = "Commit type collision after mapping to '${mappedType.wireName}' at agent_id=$agentId, index=$commitIndex (legacy type '$legacyType').",
            )
        }
        if (payloadIsNull) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                message = "Null payload_json at agent_id=$agentId, index=$commitIndex, type=$legacyType.",
            )
        }
        if (createdAtRaw == null) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                message = "Null created_at at agent_id=$agentId, index=$commitIndex, type=$legacyType.",
            )
        }
        val createdAt = parseIsoTimestamp(
            createdAtRaw,
            "agent_commits.created_at (agent_id=$agentId, index=$commitIndex, type=$legacyType)",
        )
        if (legacyType == "assistant_message") {
            assistantMessagesMerged++
        }
        if (mappedType == AgentCommitType.AssistantMessageFinal) {
            expectedFinalAssistantCommitCount++
        }
        commitsCount++
        return mappedType to createdAt
    }
}

internal fun validateAgentGraph(
    sessionIds: Set<Int>,
    rawAgentsById: Map<Int, RawSqliteAgent>,
): Pair<List<ValidatedAgentRow>, Set<Int>> {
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

    val validatedAgents = ArrayList<ValidatedAgentRow>(rawAgentsById.size)
    val depthMemo = HashMap<Int, Pair<Int, Int>>(rawAgentsById.size)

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
    return validatedAgents to rootBySession.values.toSet()
}

internal fun readAndValidateCatalog(sqlite: Connection, rootAgentIds: Set<Int>): List<ValidatedCatalogRow> {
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
                validatedCatalog.add(ValidatedCatalogRow(rootAgentId, name, cwd, createdAt, updatedAt))
            }
        }
    }
    return validatedCatalog
}

internal fun readAndValidateSessionGroups(
    sqlite: Connection,
    hasSessionGroups: Boolean,
    catalogEntries: List<ValidatedCatalogRow>,
): List<ValidatedSessionGroupRow> {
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
                    if (cwdKey != cwd.orEmpty()) {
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
                    groupsByKey[cwdKey] = ValidatedSessionGroupRow(cwdKey, cwd, groupNonce)
                }
            }
        }
    }
    for (entry in catalogEntries) {
        val key = entry.cwd.orEmpty()
        if (key !in groupsByKey) {
            groupsByKey[key] = ValidatedSessionGroupRow(key, entry.cwd, 1L)
        }
    }
    return groupsByKey.values.sortedBy { it.cwdKey }
}

internal fun readAndValidateSchedules(sqlite: Connection, validAgentIds: Set<Int>): List<ValidatedScheduleRow> {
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
                if (agentId !in validAgentIds) {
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
                    ValidatedScheduleRow(scheduleId, agentId, triggerAt, cron, description, createdAt),
                )
            }
        }
    }
    return validatedSchedules
}
