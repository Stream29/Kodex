package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfigSerializer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.eventbus.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

/** Initial `agents.durable_version` assigned on agent creation (§1.3, §2.1). */
public const val INITIAL_DURABLE_VERSION: Long = 1L

/** SQL predicate requiring the current statement to run under `READ COMMITTED` isolation. */
public const val READ_COMMITTED_ISOLATION_GUARD_SQL: String =
    "pg_catalog.current_setting('transaction_isolation') = 'read committed'"

/**
 * Ten-value durable execution phase stored in `agents.durable_phase` (§1.3, §2.1).
 *
 * Matches `agents_durable_phase_check` in `kodex-fresh-core-tables.sql` verbatim without introducing
 * any reverse dependency from `:agent-core-storage-postgres` onto `:agent-session-models`.
 */
public enum class PostgresDurablePhase(public val wireName: String) {
    Empty("empty"),
    UserMessage("user_message"),
    AssistantCommentary("assistant_commentary"),
    CompletedSuccess("completed_success"),
    CompletedFailure("completed_failure"),
    CompletedCancelled("completed_cancelled"),
    ToolPending("tool_pending"),
    AwaitPending("await_pending"),
    ToolCompleted("tool_completed"),
    Resuming("resuming");

    public val hasError: Boolean
        get() = this == CompletedFailure || this == CompletedCancelled

    public val awaitingEvent: Boolean
        get() = this == AwaitPending

    public companion object {
        private val byWireName: Map<String, PostgresDurablePhase> =
            entries.associateBy(PostgresDurablePhase::wireName)

        public fun fromWireName(wireName: String): PostgresDurablePhase =
            byWireName[wireName] ?: throw IllegalArgumentException("Unknown agents.durable_phase wireName: $wireName")

        public fun fromAgentState(state: AgentState): PostgresDurablePhase = when (state) {
            AgentState.Empty -> Empty
            AgentState.UserMessage -> UserMessage
            AgentState.AssistantCommentary -> AssistantCommentary
            AgentState.Completed.Success -> CompletedSuccess
            is AgentState.Completed.Failure -> if (state.cancelled) CompletedCancelled else CompletedFailure
            is AgentState.ToolPending -> ToolPending
            is AgentState.AwaitPending -> AwaitPending
            AgentState.ToolCompleted -> ToolCompleted
            AgentState.Resuming -> Resuming
        }
    }
}

/** Closed runner kind extracted from `agents.provider_config->>'type'` (§1.3, `agents_provider_config_check`). */
public enum class PostgresRunnerKind(public val wireName: String) {
    Responses("responses"),
    Gemini("gemini_interactions"),
    Acp("acp");

    public companion object {
        private val byWireName: Map<String, PostgresRunnerKind> =
            entries.associateBy(PostgresRunnerKind::wireName)

        public fun fromWireName(wireName: String): PostgresRunnerKind =
            byWireName[wireName] ?: throw IllegalArgumentException("Unknown agents.provider_config type: $wireName")

        public fun fromRecordedLlmConfig(config: RecordedLlmConfig): PostgresRunnerKind = when (config) {
            is Recorded.Legacy -> Responses
            is Recorded.Current -> when (config.value) {
                is LlmConfig.Responses -> Responses
                is LlmConfig.Gemini -> Gemini
                is LlmConfig.Acp -> Acp
            }
        }
    }
}

/**
 * Minimal durable runner reference projected from `agents.provider_config` without carrying full
 * provider configuration, credentials, overrides, or online status (§1.3).
 */
public data class PostgresRunnerRef(
    public val kind: PostgresRunnerKind,
    public val clientConfigId: String?,
) {
    init {
        require(clientConfigId == null || clientConfigId.isNotBlank()) {
            "PostgresRunnerRef.clientConfigId must be null or non-blank."
        }
        if (kind == PostgresRunnerKind.Acp) {
            require(clientConfigId != null) {
                "ACP PostgresRunnerRef requires a non-blank clientConfigId."
            }
        } else {
            require(clientConfigId == null) {
                "Only ACP PostgresRunnerRef may carry clientConfigId (got kind=$kind)."
            }
        }
    }

    public companion object {
        public fun fromRecordedLlmConfig(config: RecordedLlmConfig): PostgresRunnerRef = when (config) {
            is Recorded.Legacy -> PostgresRunnerRef(PostgresRunnerKind.Responses, clientConfigId = null)
            is Recorded.Current -> when (val llm = config.value) {
                is LlmConfig.Responses -> PostgresRunnerRef(PostgresRunnerKind.Responses, clientConfigId = null)
                is LlmConfig.Gemini -> PostgresRunnerRef(PostgresRunnerKind.Gemini, clientConfigId = null)
                is LlmConfig.Acp -> PostgresRunnerRef(PostgresRunnerKind.Acp, clientConfigId = llm.clientConfigId)
            }
        }
    }
}

/**
 * Locked PostgreSQL `agents` row projection carrying all outward durable fields (plane `D`), the
 * independent PG turn-issuing proof (`committedTurnClock`), and the internal recovery obligation
 * flag (`cancellingHandoffPending`) without history bodies, credentials, or full provider JSONB (§1.3, §2.1).
 *
 * [toString] omits user-authored [name] and [cwd] path to avoid leaking sensitive text into logs.
 */
public data class PostgresDurableAgentRow(
    public val tenantId: TenantId,
    public val ownerUserId: UserId,
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val parentAgentId: AgentId?,
    public val durableVersion: Long,
    public val head: TimelineHead,
    public val durablePhase: PostgresDurablePhase,
    public val hasPendingAsk: Boolean,
    public val name: String?,
    public val cwd: AgentCwd,
    public val runnerRef: PostgresRunnerRef,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
    public val activityAt: Instant?,
    public val lifecycle: SessionLifecycle?,
    public val childCount: Long,
    public val committedTurnClock: TurnClock,
    public val cancellingHandoffPending: Boolean,
) {
    init {
        require(durableVersion >= INITIAL_DURABLE_VERSION) {
            "agents.durable_version must be >= $INITIAL_DURABLE_VERSION (got $durableVersion)."
        }
        if (parentAgentId == null) {
            require(rootAgentId == agentId) {
                "Root agent $agentId must have rootAgentId == agentId (got $rootAgentId)."
            }
            require(lifecycle != null) {
                "Root agent $agentId requires a non-null lifecycle."
            }
        } else {
            require(parentAgentId != agentId) {
                "Subagent $agentId cannot reference itself as parent."
            }
            require(rootAgentId != agentId) {
                "Subagent $agentId cannot reference itself as root."
            }
            require(lifecycle == null) {
                "Subagent $agentId must have lifecycle == null."
            }
        }
        require(childCount >= 0L) {
            "agents.child_count must be non-negative (got $childCount)."
        }
        if (head.headIndex == 0L) {
            require(durablePhase == PostgresDurablePhase.Empty) {
                "Empty history (head_commit_index == 0) requires durable_phase == empty (got $durablePhase)."
            }
            require(!hasPendingAsk) {
                "Empty history (head_commit_index == 0) cannot have has_pending_ask == true."
            }
            require(activityAt == null) {
                "Empty history (head_commit_index == 0) must have activity_at == null."
            }
        } else {
            require(activityAt != null) {
                "Non-empty history (head_commit_index == ${head.headIndex}) requires non-null activity_at."
            }
        }
    }

    public val isRoot: Boolean
        get() = parentAgentId == null

    public val hasError: Boolean
        get() = durablePhase.hasError

    public val awaitingEvent: Boolean
        get() = durablePhase.awaitingEvent

    /**
     * Compares identity and all outward public durable facts (`D`), excluding [durableVersion],
     * independent PG [committedTurnClock], and internal [cancellingHandoffPending] (§1.3).
     */
    public fun hasSameOutwardDurableFacts(other: PostgresDurableAgentRow): Boolean =
        tenantId == other.tenantId &&
            ownerUserId == other.ownerUserId &&
            agentId == other.agentId &&
            rootAgentId == other.rootAgentId &&
            parentAgentId == other.parentAgentId &&
            head == other.head &&
            durablePhase == other.durablePhase &&
            hasPendingAsk == other.hasPendingAsk &&
            name == other.name &&
            cwd == other.cwd &&
            runnerRef == other.runnerRef &&
            createdAt == other.createdAt &&
            updatedAt == other.updatedAt &&
            activityAt == other.activityAt &&
            lifecycle == other.lifecycle &&
            childCount == other.childCount

    override fun toString(): String =
        "PostgresDurableAgentRow(agentId=$agentId, rootAgentId=$rootAgentId, parentAgentId=$parentAgentId, " +
            "durableVersion=$durableVersion, head=$head, durablePhase=${durablePhase.wireName}, " +
            "hasPendingAsk=$hasPendingAsk, runnerKind=${runnerRef.kind.wireName}, " +
            "lifecycleKind=${lifecycle?.kind?.wireName}, childCount=$childCount, " +
            "committedTurnClock=${committedTurnClock.value}, cancellingHandoffPending=$cancellingHandoffPending)"
}

/**
 * Outcome of a single-transaction durable write/reconciliation on one locked `agents` row (§1.3, §2.2).
 *
 * When [changed] is `true`, outward durable facts changed and `after.durableVersion == before.durableVersion + 1L`.
 * When [changed] is `false`, no outward durable fact changed and `after.durableVersion == before.durableVersion`.
 */
public data class PostgresDurableMutationResult(
    public val before: PostgresDurableAgentRow,
    public val after: PostgresDurableAgentRow,
    public val changed: Boolean,
) {
    init {
        require(
            before.tenantId == after.tenantId &&
                before.ownerUserId == after.ownerUserId &&
                before.agentId == after.agentId &&
                before.rootAgentId == after.rootAgentId &&
                before.parentAgentId == after.parentAgentId,
        ) {
            "Durable mutation cannot change immutable agent identity (${before.agentId} vs ${after.agentId})."
        }
        if (changed) {
            require(after.durableVersion == before.durableVersion + 1L) {
                "Changed durable mutation must advance durable_version by exactly 1 (${before.durableVersion} -> ${after.durableVersion})."
            }
        } else {
            require(after.durableVersion == before.durableVersion) {
                "Unchanged durable mutation must preserve durable_version (${before.durableVersion} vs ${after.durableVersion})."
            }
        }
    }
}

/** Timestamp update strategy applied alongside history projection refresh in [syncDurableHistoryProjection]. */
public sealed interface DurableTimestampAction {
    /** Preserve existing `agents.created_at` and `agents.updated_at`. */
    public data object Keep : DurableTimestampAction

    /** Set `updated_at = timestamp` (and `created_at = timestamp` when `commitIndex == 1L`). */
    public data class AppendCommit(
        public val commitIndex: Long,
        public val timestamp: Instant,
    ) : DurableTimestampAction {
        init {
            require(commitIndex >= 1L) {
                "AppendCommit.commitIndex must be >= 1 (got $commitIndex)."
            }
        }
    }

    /** Recompute `created_at` (earliest commit) and `updated_at` (latest commit), clearing both if history is empty. */
    public data object RecomputeFromCommits : DurableTimestampAction
}

/**
 * Computes the next `agents.durable_version` (`currentVersion + 1L`) or throws
 * [DynamicEventException] with [DynamicEventErrorCode.GenerationExhausted] at [Long.MAX_VALUE]
 * without wrapping around (§1.3).
 */
public fun nextDurableVersionOrThrow(agentId: AgentId, currentVersion: Long): Long {
    require(currentVersion >= INITIAL_DURABLE_VERSION) {
        "agents.durable_version must be >= $INITIAL_DURABLE_VERSION (got $currentVersion)."
    }
    if (currentVersion == Long.MAX_VALUE) {
        throw DynamicEventException(
            DynamicEventErrorCode.GenerationExhausted,
            "Agent $agentId durable_version is exhausted.",
        )
    }
    return currentVersion + 1L
}

/**
 * Populates all eight U03 durable projection / recovery columns on a freshly inserted empty `agents` row
 * (`durable_phase = 'empty'`, `has_pending_ask = false`, `root_agent_id`, `head_commit_index = 0`,
 * `durable_version = 1`, `child_count = 0`, `activity_at = null`, `cancelling_handoff_pending = false`, §2.1).
 */
public fun UpdateBuilder<*>.initializeDurableProjection(rootAgentId: AgentId) {
    this[AgentsTable.durablePhase] = PostgresDurablePhase.Empty.wireName
    this[AgentsTable.hasPendingAsk] = false
    this[AgentsTable.rootAgentId] = rootAgentId.value
    this[AgentsTable.headCommitIndex] = 0L
    this[AgentsTable.durableVersion] = INITIAL_DURABLE_VERSION
    this[AgentsTable.childCount] = 0L
    this[AgentsTable.activityAt] = null
    this[AgentsTable.cancellingHandoffPending] = false
}

/**
 * Fail-closed PostgreSQL 17 expression deriving the ten-value `agents.durable_phase` from a trusted
 * `agent_history_position(...)` table alias [positionAlias] (§1.3, matching `target-shape.sql` Stage 6).
 *
 * Evaluates to `NULL::text` (violating `NOT NULL` / CHECK) if a stored pending or failure payload is corrupt.
 */
public fun durablePhaseFromPositionSql(positionAlias: String): String = """
    CASE
        WHEN $positionAlias.pending_payload IS NOT NULL
             AND pg_catalog.jsonb_typeof($positionAlias.pending_payload -> 'items') <> 'array' THEN NULL::text
        WHEN $positionAlias.pending_payload IS NOT NULL
             AND pg_catalog.jsonb_array_length($positionAlias.pending_payload -> 'items') > 0 THEN
            CASE
                WHEN EXISTS (
                    SELECT 1
                    FROM pg_catalog.jsonb_array_elements($positionAlias.pending_payload -> 'items') AS p(item)
                    WHERE pg_catalog.jsonb_typeof(p.item) <> 'object'
                       OR pg_catalog.jsonb_typeof(p.item -> 'type') <> 'string'
                ) THEN NULL::text
                WHEN EXISTS (
                    SELECT 1
                    FROM pg_catalog.jsonb_array_elements($positionAlias.pending_payload -> 'items') AS p(item)
                    WHERE (p.item ->> 'type') NOT IN ('await_event', 'spawn_terminal_await')
                ) THEN 'tool_pending'
                ELSE 'await_pending'
            END
        WHEN $positionAlias.state_type IS NULL THEN 'empty'
        WHEN $positionAlias.state_type = 'Completed.Failure' THEN
            CASE
                WHEN $positionAlias.state_payload IS NULL
                     OR pg_catalog.jsonb_typeof($positionAlias.state_payload) <> 'object' THEN NULL::text
                WHEN (($positionAlias.state_payload -> 'abort_reason') IS NOT NULL)
                     AND pg_catalog.jsonb_typeof($positionAlias.state_payload -> 'abort_reason') <> 'null'
                     AND (
                         pg_catalog.jsonb_typeof($positionAlias.state_payload -> 'abort_reason') <> 'string'
                         OR ($positionAlias.state_payload ->> 'abort_reason') NOT IN ('cancelled', 'interrupted', 'failed', 'non_message_stop')
                     ) THEN NULL::text
                WHEN ($positionAlias.state_payload ->> 'abort_reason') = 'cancelled' THEN 'completed_cancelled'
                ELSE 'completed_failure'
            END
        WHEN $positionAlias.state_type IN ('Completed.Success', 'AssistantMessage.Final', 'CompactionPoint') THEN 'completed_success'
        WHEN $positionAlias.state_type = 'Resume' THEN 'resuming'
        WHEN $positionAlias.state_type IN ('IndexEvent.Steer', 'Work.Event') THEN 'user_message'
        WHEN $positionAlias.state_type = 'Work.CompletedTool' THEN 'tool_completed'
        WHEN $positionAlias.state_type IN ('AssistantMessage.Commentary', 'Work.Reasoning', 'Work.Unknown') THEN 'assistant_commentary'
        ELSE NULL::text
    END
""".trimIndent()

private const val DURABLE_AGENT_ROW_COLUMNS_SQL: String = """
    a.tenant_id,
    a.owner_user_id,
    a.agent_id,
    a.root_agent_id,
    a.parent_agent_id,
    a.durable_version,
    a.revert_clock,
    a.head_commit_index,
    a.durable_phase,
    a.has_pending_ask,
    a.name,
    a.cwd_environment,
    a.cwd_path,
    a.provider_config->>'type',
    CASE WHEN a.provider_config->>'type' = 'acp' THEN a.provider_config->>'clientConfigId' ELSE NULL END,
    a.created_at,
    a.updated_at,
    a.activity_at,
    a.session_type,
    a.archived_at,
    a.child_count,
    a.turn_clock,
    a.cancelling_handoff_pending
"""

private fun ResultSet.readInstantOrNull(columnIndex: Int): Instant? =
    getObject(columnIndex, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()

private fun ResultSet.toPostgresDurableAgentRow(): PostgresDurableAgentRow {
    val tenantId = TenantId(getString(1))
    val ownerUserId = UserId(getString(2))
    val agentId = AgentId(getInt(3))
    val rootAgentId = AgentId(getInt(4))
    val parentAgentId = getInt(5).let { if (wasNull()) null else AgentId(it) }
    val durableVersion = getLong(6)
    val revertClock = RevertClock(getLong(7))
    val headCommitIndex = getLong(8)
    val durablePhase = PostgresDurablePhase.fromWireName(getString(9))
    val hasPendingAsk = getBoolean(10)
    val name = getString(11)
    val cwd = AgentCwd(environmentId = getString(12), path = getString(13))
    val runnerKind = PostgresRunnerKind.fromWireName(getString(14))
    val acpClientConfigId = getString(15)
    val createdAt = readInstantOrNull(16)
    val updatedAt = readInstantOrNull(17)
    val activityAt = readInstantOrNull(18)
    val sessionType = AgentSessionType.fromWireName(getString(19))
    val archivedAt = readInstantOrNull(20)
    val childCount = getLong(21)
    val committedTurnClock = TurnClock(getLong(22))
    val cancellingHandoffPending = getBoolean(23)

    val lifecycle = if (parentAgentId == null) {
        check(sessionType != AgentSessionType.Subagent) {
            "Root agent $agentId cannot carry session_type=Subagent."
        }
        sessionType.rootLifecycle(archivedAt)
    } else {
        check(sessionType == AgentSessionType.Subagent && archivedAt == null) {
            "Subagent $agentId must carry session_type=Subagent and archived_at IS NULL."
        }
        null
    }

    return PostgresDurableAgentRow(
        tenantId = tenantId,
        ownerUserId = ownerUserId,
        agentId = agentId,
        rootAgentId = rootAgentId,
        parentAgentId = parentAgentId,
        durableVersion = durableVersion,
        head = TimelineHead(revertClock = revertClock, headIndex = headCommitIndex),
        durablePhase = durablePhase,
        hasPendingAsk = hasPendingAsk,
        name = name,
        cwd = cwd,
        runnerRef = PostgresRunnerRef(kind = runnerKind, clientConfigId = acpClientConfigId),
        createdAt = createdAt,
        updatedAt = updatedAt,
        activityAt = activityAt,
        lifecycle = lifecycle,
        childCount = childCount,
        committedTurnClock = committedTurnClock,
        cancellingHandoffPending = cancellingHandoffPending,
    )
}

/**
 * Reads the locked `agents` durable projection row on the caller's existing [Connection] without
 * opening a new transaction or transferring full `provider_config` JSONB.
 */
public fun Connection.readDurableAgentRow(agentId: AgentId): PostgresDurableAgentRow? =
    prepareStatement(
        """
        SELECT $DURABLE_AGENT_ROW_COLUMNS_SQL
        FROM agents AS a
        WHERE a.agent_id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs -> if (rs.next()) rs.toPostgresDurableAgentRow() else null }
    }

/** Exposed [JdbcTransaction] delegate for [Connection.readDurableAgentRow]. */
public fun JdbcTransaction.readDurableAgentRow(agentId: AgentId): PostgresDurableAgentRow? =
    (connection.connection as Connection).readDurableAgentRow(agentId)

/** Reads the locked `agents` durable projection row on [this] [Connection], throwing if absent. */
public fun Connection.requireDurableAgentRow(agentId: AgentId): PostgresDurableAgentRow =
    checkNotNull(readDurableAgentRow(agentId)) { "Missing Agent $agentId." }

/** Exposed [JdbcTransaction] delegate for [Connection.requireDurableAgentRow]. */
public fun JdbcTransaction.requireDurableAgentRow(agentId: AgentId): PostgresDurableAgentRow =
    (connection.connection as Connection).requireDurableAgentRow(agentId)

/**
 * Atomically updates `agents` execution binding (`cwd_environment`, `cwd_path`, `provider_config`)
 * and monotonically advances `terminal_auth_floor` whenever `cwd_environment` changes, without
 * touching retired `catalog_frontier` or advancing `durable_version` prematurely.
 *
 * Caller must already hold the business lock on `agents(agentId)` and conclude the transaction via
 * [syncDurableHistoryProjection] or [commitDurableVersionIfChanged] before flushing `projection_lane`.
 */
public fun Connection.updateAgentExecutionBinding(
    agentId: AgentId,
    settings: KodexAgentSettings,
): Boolean {
    val encodedProvider = OpenAiJsonCodec.encodeToString(
        RecordedLlmConfigSerializer,
        settings.runner.providerConfig,
    )
    return prepareStatement(
        """
        UPDATE agents
        SET terminal_auth_floor = CASE
                WHEN cwd_environment IS DISTINCT FROM ? THEN GREATEST(terminal_auth_floor, terminal_session_clock)
                ELSE terminal_auth_floor
            END,
            cwd_environment = ?,
            cwd_path = ?,
            provider_config = ?::jsonb
        WHERE agent_id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, settings.cwd.environmentId)
        stmt.setString(2, settings.cwd.environmentId)
        stmt.setString(3, settings.cwd.path)
        stmt.setString(4, encodedProvider)
        stmt.setInt(5, agentId.value)
        stmt.executeUpdate() == 1
    }
}

/** Exposed [JdbcTransaction] delegate for [Connection.updateAgentExecutionBinding]. */
public fun JdbcTransaction.updateAgentExecutionBinding(
    agentId: AgentId,
    settings: KodexAgentSettings,
): Boolean = (connection.connection as Connection).updateAgentExecutionBinding(agentId, settings)

/**
 * Atomically adjusts `agents.child_count` by [delta] on an already-locked parent row, enforcing
 * non-negativity (`child_count + delta >= 0`). Caller commits `durable_version` once via
 * [commitDurableVersionIfChanged] after finishing all parent mutations in the transaction.
 */
public fun Connection.adjustAgentChildCount(
    parentAgentId: AgentId,
    delta: Long,
): Long {
    if (delta == 0L) {
        return requireDurableAgentRow(parentAgentId).childCount
    }
    return prepareStatement(
        """
        UPDATE agents
        SET child_count = child_count + ?
        WHERE agent_id = ?
          AND child_count + ? >= 0
        RETURNING child_count
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, delta)
        stmt.setInt(2, parentAgentId.value)
        stmt.setLong(3, delta)
        stmt.executeQuery().use { rs ->
            check(rs.next()) {
                "Missing parent Agent $parentAgentId or child_count underflow for delta=$delta."
            }
            rs.getLong(1)
        }
    }
}

/** Exposed [JdbcTransaction] delegate for [Connection.adjustAgentChildCount]. */
public fun JdbcTransaction.adjustAgentChildCount(
    parentAgentId: AgentId,
    delta: Long,
): Long = (connection.connection as Connection).adjustAgentChildCount(parentAgentId, delta)

/**
 * Updates internal recovery column `agents.cancelling_handoff_pending` without advancing
 * `durable_version` or affecting outward plane `D` (§1.3, §2.1).
 *
 * Returns `true` iff the column value actually changed.
 */
public fun Connection.setCancellingHandoffPending(
    agentId: AgentId,
    pending: Boolean,
): Boolean = prepareStatement(
    """
    UPDATE agents
    SET cancelling_handoff_pending = ?
    WHERE agent_id = ?
      AND cancelling_handoff_pending IS DISTINCT FROM ?
    """.trimIndent(),
).use { stmt ->
    stmt.setBoolean(1, pending)
    stmt.setInt(2, agentId.value)
    stmt.setBoolean(3, pending)
    stmt.executeUpdate() != 0
}

/** Exposed [JdbcTransaction] delegate for [Connection.setCancellingHandoffPending]. */
public fun JdbcTransaction.setCancellingHandoffPending(
    agentId: AgentId,
    pending: Boolean,
): Boolean = (connection.connection as Connection).setCancellingHandoffPending(agentId, pending)

private fun Connection.updateDerivedHistoryColumnsReturningRow(
    agentId: AgentId,
    expectedDurableVersion: Long,
    timestampAction: DurableTimestampAction,
): PostgresDurableAgentRow {
    val firstCommitSelect = if (timestampAction is DurableTimestampAction.RecomputeFromCommits) {
        ",\n            first_row.created_at AS first_created_at"
    } else {
        ""
    }
    val firstCommitJoin = if (timestampAction is DurableTimestampAction.RecomputeFromCommits) {
        """
        LEFT JOIN LATERAL (
            SELECT c.created_at
            FROM agent_commits c
            WHERE c.agent_id = target.agent_id
            ORDER BY c.commit_index ASC, c.part_index ASC
            LIMIT 1
        ) AS first_row ON TRUE
        """.trimIndent().let { "\n        $it" }
    } else {
        ""
    }
    val timestampSetClause = when (timestampAction) {
        DurableTimestampAction.Keep -> ""
        is DurableTimestampAction.AppendCommit -> if (timestampAction.commitIndex == 1L) {
            ",\n            created_at = ?,\n            updated_at = ?"
        } else {
            ",\n            updated_at = ?"
        }
        DurableTimestampAction.RecomputeFromCommits ->
            ",\n            created_at = derived.first_created_at,\n            updated_at = derived.activity_at"
    }
    return prepareStatement(
        """
        WITH target AS (SELECT ?::integer AS agent_id),
        derived AS (
            SELECT
                target.agent_id,
                ${durablePhaseFromPositionSql("pos")} AS durable_phase,
                ${pendingAskSql("target.agent_id")} AS has_pending_ask,
                COALESCE(head_row.commit_index, 0::bigint) AS head_commit_index,
                head_row.created_at AS activity_at$firstCommitSelect
            FROM target
            LEFT JOIN LATERAL agent_history_position(target.agent_id, 9223372036854775807) AS pos ON TRUE
            LEFT JOIN LATERAL (
                SELECT c.commit_index, c.created_at
                FROM agent_commits c
                WHERE c.agent_id = target.agent_id
                ORDER BY c.commit_index DESC, c.part_index DESC
                LIMIT 1
            ) AS head_row ON TRUE$firstCommitJoin
        )
        UPDATE agents AS a
        SET durable_phase = derived.durable_phase,
            has_pending_ask = derived.has_pending_ask,
            head_commit_index = derived.head_commit_index,
            activity_at = derived.activity_at$timestampSetClause
        FROM derived
        WHERE a.agent_id = derived.agent_id
          AND a.durable_version = ?
          AND $READ_COMMITTED_ISOLATION_GUARD_SQL
        RETURNING $DURABLE_AGENT_ROW_COLUMNS_SQL
        """.trimIndent(),
    ).use { stmt ->
        var nextParam = 1
        stmt.setInt(nextParam++, agentId.value)
        if (timestampAction is DurableTimestampAction.AppendCommit) {
            val normalizedTs = OffsetDateTime.ofInstant(
                timestampAction.timestamp.normalizeToPostgresMicros().toJavaInstant(),
                ZoneOffset.UTC,
            )
            if (timestampAction.commitIndex == 1L) {
                stmt.setObject(nextParam++, normalizedTs)
            }
            stmt.setObject(nextParam++, normalizedTs)
        }
        stmt.setLong(nextParam, expectedDurableVersion)
        stmt.executeQuery().use { rs ->
            check(rs.next()) {
                "Missing Agent $agentId, durable_version mismatch (expected=$expectedDurableVersion), or transaction isolation is not READ COMMITTED."
            }
            rs.toPostgresDurableAgentRow()
        }
    }
}

private fun Connection.advanceDurableVersionRow(
    agentId: AgentId,
    expectedVersion: Long,
): Long {
    val nextVersion = nextDurableVersionOrThrow(agentId, expectedVersion)
    val updated = prepareStatement(
        """
        UPDATE agents
        SET durable_version = ?
        WHERE agent_id = ?
          AND durable_version = ?
          AND durable_version < 9223372036854775807
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, nextVersion)
        stmt.setInt(2, agentId.value)
        stmt.setLong(3, expectedVersion)
        stmt.executeUpdate()
    }
    check(updated == 1) {
        "Failed to advance durable_version for Agent $agentId from $expectedVersion (updated=$updated)."
    }
    return nextVersion
}

/**
 * Recomputes history-derived durable columns (`durable_phase`, `has_pending_ask`, `head_commit_index`,
 * `activity_at`, `created_at`, `updated_at`) on a newly created Fork row within its creation
 * transaction, keeping `durable_version == 1` (§1.3, §2.1).
 */
public fun Connection.initializeForkDurableProjection(agentId: AgentId): PostgresDurableAgentRow =
    updateDerivedHistoryColumnsReturningRow(
        agentId = agentId,
        expectedDurableVersion = INITIAL_DURABLE_VERSION,
        timestampAction = DurableTimestampAction.RecomputeFromCommits,
    )

/** Exposed [JdbcTransaction] delegate for [Connection.initializeForkDurableProjection]. */
public fun JdbcTransaction.initializeForkDurableProjection(agentId: AgentId): PostgresDurableAgentRow =
    (connection.connection as Connection).initializeForkDurableProjection(agentId)

/**
 * Recomputes history-derived durable columns (`durable_phase`, `has_pending_ask`, `head_commit_index`,
 * `activity_at`, plus optional timestamps per [timestampAction]) under `READ COMMITTED`, compares the
 * resulting outward `D` against [before] (captured inside the business lock prior to transaction
 * mutations), and advances `durable_version` at most once if outward durable facts changed (§1.3, §2.3).
 *
 * Throws [DynamicEventException] with [DynamicEventErrorCode.GenerationExhausted] without wrapping
 * if outward durable facts changed while `before.durableVersion == Long.MAX_VALUE`.
 */
public fun Connection.syncDurableHistoryProjection(
    before: PostgresDurableAgentRow,
    timestampAction: DurableTimestampAction = DurableTimestampAction.Keep,
): PostgresDurableMutationResult {
    val candidate = updateDerivedHistoryColumnsReturningRow(
        agentId = before.agentId,
        expectedDurableVersion = before.durableVersion,
        timestampAction = timestampAction,
    )
    if (before.hasSameOutwardDurableFacts(candidate)) {
        return PostgresDurableMutationResult(before = before, after = candidate, changed = false)
    }
    val nextVersion = advanceDurableVersionRow(before.agentId, before.durableVersion)
    return PostgresDurableMutationResult(
        before = before,
        after = candidate.copy(durableVersion = nextVersion),
        changed = true,
    )
}

/** Exposed [JdbcTransaction] delegate for [Connection.syncDurableHistoryProjection]. */
public fun JdbcTransaction.syncDurableHistoryProjection(
    before: PostgresDurableAgentRow,
    timestampAction: DurableTimestampAction = DurableTimestampAction.Keep,
): PostgresDurableMutationResult =
    (connection.connection as Connection).syncDurableHistoryProjection(before, timestampAction)

/**
 * Finalizes a non-history `agents` mutation (such as rename, title CAS, archive/unarchive, schedule
 * lifecycle flip, execution binding edit, or parent `child_count` update) in the caller's existing
 * transaction: reads the current locked row, verifies `durable_version` has not already been bumped,
 * and advances `durable_version` once iff outward durable facts changed relative to [before] (§1.3, §2.3).
 *
 * Throws [DynamicEventException] with [DynamicEventErrorCode.GenerationExhausted] without wrapping
 * if outward durable facts changed while `before.durableVersion == Long.MAX_VALUE`.
 */
public fun Connection.commitDurableVersionIfChanged(
    before: PostgresDurableAgentRow,
): PostgresDurableMutationResult {
    val current = requireDurableAgentRow(before.agentId)
    check(current.durableVersion == before.durableVersion) {
        "Agent ${before.agentId} durable_version already changed inside transaction (${before.durableVersion} -> ${current.durableVersion})."
    }
    if (before.hasSameOutwardDurableFacts(current)) {
        return PostgresDurableMutationResult(before = before, after = current, changed = false)
    }
    val nextVersion = advanceDurableVersionRow(before.agentId, before.durableVersion)
    return PostgresDurableMutationResult(
        before = before,
        after = current.copy(durableVersion = nextVersion),
        changed = true,
    )
}

/** Exposed [JdbcTransaction] delegate for [Connection.commitDurableVersionIfChanged]. */
public fun JdbcTransaction.commitDurableVersionIfChanged(
    before: PostgresDurableAgentRow,
): PostgresDurableMutationResult =
    (connection.connection as Connection).commitDurableVersionIfChanged(before)
