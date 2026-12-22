package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.postgresql.util.PGobject
import kotlin.time.Instant

private class AgentProviderConfigColumnType : ColumnType<AgentProviderConfig>() {
    override fun sqlType(): String = "JSONB"

    override fun valueFromDB(value: Any): AgentProviderConfig =
        OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), value.toString())

    override fun notNullValueToDB(value: AgentProviderConfig): Any = PGobject().apply {
        type = "jsonb"
        this.value = OpenAiJsonCodec.encodeToString(AgentProviderConfig.serializer(), value)
    }
}

/** Canonical Exposed table mapping for `agents`. */
public object AgentsTable : Table("agents") {
    public val agentId: Column<Int> = integer("agent_id").autoIncrement()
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
    public val turnOpen: Column<Boolean> = bool("turn_open").default(false)
    public val cwdEnvironment: Column<String> = text("cwd_environment")
    public val cwdPath: Column<String> = text("cwd_path")
    public val providerConfig: Column<AgentProviderConfig> = registerColumn("provider_config", AgentProviderConfigColumnType())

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

/** Read-only catalog projection for all top-level sessions (Responses and ACP). */
public object SessionCatalogViewTable : Table("session_catalog_view") {
    public val rootAgentId: Column<Int> = integer("root_agent_id")
    public val cwdEnvironment: Column<String> = text("cwd_environment")
    public val cwdPath: Column<String> = text("cwd_path")
    public val providerConfig: Column<AgentProviderConfig> = registerColumn("provider_config", AgentProviderConfigColumnType())
    public val name: Column<String?> = text("name").nullable()
    public val archivedAt: Column<Instant?> = instantWithTimeZone("archived_at").nullable()
    public val sessionLifecycle: Column<String> = text("session_lifecycle")
    public val sessionType: Column<String> = text("session_type")
    public val frontierIsError: Column<Boolean> = bool("frontier_is_error")
    public val createdAt: Column<Instant?> = instantWithTimeZone("created_at").nullable()
    public val updatedAt: Column<Instant?> = instantWithTimeZone("updated_at").nullable()
}

/** Operator-managed ACP client configurations. */
public object AcpClientConfigsTable : Table("acp_client_configs") {
    public val configId: Column<String> = text("config_id")
    public val name: Column<String> = text("name")
    public val environmentId: Column<String> = text("environment_id")
    public val command: Column<String> = text("command")
    public val argsJson: Column<String> = text("args_json")
    public val defaultsJson: Column<String> = text("defaults_json")
    public val cachedConfigOptionsJson: Column<String> = text("cached_config_options_json")
    public val updatedAt: Column<Instant> = instantWithTimeZone("updated_at")

    override val primaryKey: PrimaryKey = PrimaryKey(configId)
}

/** Durable schedule configuration and delivery sequence, independent of the active L0 job. */
public object SchedulesTable : Table("schedules") {
    public val scheduleId: Column<Long> = long("schedule_id").autoIncrement()
    public val rootAgentId: Column<Int> = integer("root_agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    public val description: Column<String> = text("description")
    public val createdAt: Column<Instant> = instantWithTimeZone("created_at")
    public val message: Column<String> = text("message")
    public val enabled: Column<Boolean> = bool("enabled").default(true)
    public val triggerKind: Column<String> = text("trigger_kind")
    public val triggerAt: Column<Instant?> = instantWithTimeZone("trigger_at").nullable()
    public val cron: Column<String?> = text("cron").nullable()
    public val zoneId: Column<String?> = text("zone_id").nullable()
    public val fireSeq: Column<Long> = long("fire_seq").default(0L)

    override val primaryKey: PrimaryKey = PrimaryKey(scheduleId)
}
