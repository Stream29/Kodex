package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfigSerializer
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.postgresql.util.PGobject
import kotlin.time.Instant

private class RecordedLlmConfigColumnType : ColumnType<RecordedLlmConfig>() {
    override fun sqlType(): String = "JSONB"

    override fun valueFromDB(value: Any): RecordedLlmConfig =
        OpenAiJsonCodec.decodeFromString(RecordedLlmConfigSerializer, value.toString())

    override fun notNullValueToDB(value: RecordedLlmConfig): Any = PGobject().apply {
        type = "jsonb"
        this.value = OpenAiJsonCodec.encodeToString(RecordedLlmConfigSerializer, value)
    }
}

/**
 * Decodes and validates PostgreSQL `agents.turn_status` (`'parked'`, `'open'`, `'interrupted'`)
 * against the database invariant `turn_status = 'parked' OR turn_clock > 0`.
 */
public fun parsePostgresTurnStatus(
    raw: String?,
    turnClock: TurnClock,
    agentId: AgentId,
): TurnStatus {
    val status = when (raw) {
        TurnStatus.Parked.wireName -> TurnStatus.Parked
        TurnStatus.Open.wireName -> TurnStatus.Open
        TurnStatus.Interrupted.wireName -> TurnStatus.Interrupted
        null -> error("agents.turn_status returned NULL for $agentId.")
        else -> error("Unknown agents.turn_status '$raw' for $agentId.")
    }
    check(status == TurnStatus.Parked || turnClock.value > 0L) {
        "Inconsistent agents row for $agentId: turn_status='${status.wireName}' with turn_clock=${turnClock.value}."
    }
    return status
}

/** Canonical Exposed table mapping for `agents`. */
public object AgentsTable : Table("agents") {
    public val agentId: Column<Int> = integer("agent_id").autoIncrement()
    public val tenantId: Column<String> = text("tenant_id")
    public val ownerUserId: Column<String> = text("owner_user_id")
    public val sessionType: Column<String> = text("session_type")
    public val name: Column<String?> = text("name").nullable()
    public val createdAt: Column<Instant?> = instantWithTimeZone("created_at").nullable()
    public val updatedAt: Column<Instant?> = instantWithTimeZone("updated_at").nullable()
    public val archivedAt: Column<Instant?> = instantWithTimeZone("archived_at").nullable()
    public val parentAgentId: Column<Int?> =
        integer("parent_agent_id").references(agentId, onDelete = ReferenceOption.CASCADE).nullable()
    public val revertClock: Column<Long> = long("revert_clock").default(0L)
    public val askClock: Column<Long> = long("ask_clock").default(0L)
    public val terminalSessionClock: Column<Long> = long("terminal_session_clock").default(0L)
    public val terminalAuthFloor: Column<Long> = long("terminal_auth_floor").default(0L)
    public val turnClock: Column<Long> = long("turn_clock").default(0L)
    public val turnStatus: Column<String> = text("turn_status").default(TurnStatus.Parked.wireName)
    public val cwdEnvironment: Column<String> = text("cwd_environment")
    public val cwdPath: Column<String> = text("cwd_path")
    public val providerConfig: Column<RecordedLlmConfig> = registerColumn("provider_config", RecordedLlmConfigColumnType())
    public val durablePhase: Column<String> = text("durable_phase")
    public val hasPendingAsk: Column<Boolean> = bool("has_pending_ask")
    public val rootAgentId: Column<Int> = integer("root_agent_id")
    public val headCommitIndex: Column<Long> = long("head_commit_index")
    public val durableVersion: Column<Long> = long("durable_version")
    public val childCount: Column<Long> = long("child_count")
    public val activityAt: Column<Instant?> = instantWithTimeZone("activity_at").nullable()
    public val cancellingHandoffPending: Column<Boolean> = bool("cancelling_handoff_pending").default(false)

    override val primaryKey: PrimaryKey = PrimaryKey(agentId)
}

/** Canonical Exposed table mapping for `agent_commits`. */
public object AgentCommitsTable : Table("agent_commits") {
    public val id: Column<Long> = long("id").autoIncrement()
    public val agentId: Column<Int> =
        integer("agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    public val commitIndex: Column<Long> = long("commit_index")
    public val partIndex: Column<Int> = integer("part_index").default(0)
    public val commitType: Column<String> = text("commit_type")
    public val createdAt: Column<Instant> = instantWithTimeZone("created_at")
    public val payload: Column<String> = registerColumn("payload", io.github.stream29.kodex.eventbus.postgres.RawJsonbColumnType())
    public val sourceEventId: Column<String?> = text("source_event_id").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}

/** Canonical Exposed table mapping for private narrow receipts `agent_compact_receipts`. */
public object AgentCompactReceiptsTable : Table("agent_compact_receipts") {
    public val agentId: Column<Int> =
        integer("agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    public val commandId: Column<String> = text("command_id")
    public val targetRevertClock: Column<Long?> = long("target_revert_clock").nullable()
    public val executedRevertClock: Column<Long> = long("executed_revert_clock")
    public val resumeIntent: Column<String> = text("resume_intent")
    public val outcomeKind: Column<String> = text("outcome_kind")
    public val checkpointIndex: Column<Long?> = long("checkpoint_index").nullable()
    public val unchangedReason: Column<String?> = text("unchanged_reason").nullable()
    public val executionFollowup: Column<String> = text("execution_followup")
    public val createdAt: Column<Instant> = instantWithTimeZone("created_at")

    override val primaryKey: PrimaryKey = PrimaryKey(agentId, commandId)
}

/** Read-only catalog projection for all top-level sessions (Responses and ACP). */
public object SessionCatalogViewTable : Table("session_catalog_view") {
    public val rootAgentId: Column<Int> = integer("root_agent_id")
    public val tenantId: Column<String> = text("tenant_id")
    public val ownerUserId: Column<String> = text("owner_user_id")
    public val cwdEnvironment: Column<String> = text("cwd_environment")
    public val cwdPath: Column<String> = text("cwd_path")
    public val providerConfig: Column<RecordedLlmConfig> = registerColumn("provider_config", RecordedLlmConfigColumnType())
    public val name: Column<String?> = text("name").nullable()
    public val archivedAt: Column<Instant?> = instantWithTimeZone("archived_at").nullable()
    public val sessionLifecycle: Column<String> = text("session_lifecycle")
    public val sessionType: Column<String> = text("session_type")
    public val frontierIsError: Column<Boolean> = bool("frontier_is_error")
    public val createdAt: Column<Instant?> = instantWithTimeZone("created_at").nullable()
    public val updatedAt: Column<Instant?> = instantWithTimeZone("updated_at").nullable()
}
