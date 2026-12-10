package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTimeColumnType
import org.postgresql.util.PGobject
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant

/**
 * Exposed column type mapping [kotlin.time.Instant] directly to PostgreSQL `TIMESTAMPTZ`
 * (`TIMESTAMP WITH TIME ZONE`) with full sub-second precision.
 */
public class PostgresInstantColumnType : OffsetDateTimeColumnType<Instant>() {
    override fun toOffsetDateTime(value: Instant): OffsetDateTime =
        OffsetDateTime.ofInstant(
            java.time.Instant.ofEpochSecond(value.epochSeconds, value.nanosecondsOfSecond.toLong()),
            ZoneOffset.UTC,
        )

    override fun fromOffsetDateTime(datetime: OffsetDateTime): Instant {
        val javaInstant = datetime.toInstant()
        return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
    }

    override fun valueFromDB(value: Any): Instant? = when (value) {
        is Instant -> value
        is java.sql.Timestamp -> {
            val ji = value.toInstant()
            Instant.fromEpochSeconds(ji.epochSecond, ji.nano)
        }
        else -> super.valueFromDB(value)
    }
}

/** Registers a PostgreSQL `TIMESTAMPTZ` column backed by [kotlin.time.Instant]. */
public fun Table.instantWithTimeZone(name: String): Column<Instant> =
    registerColumn(name, PostgresInstantColumnType())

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
    public val rootAgentId: Column<Int> = integer("root_agent_id")
    public val parentAgentId: Column<Int?> =
        integer("parent_agent_id").references(agentId, onDelete = ReferenceOption.CASCADE).nullable()
    public val completed: Column<Boolean> = bool("completed").default(false)
    public val cacheNonce: Column<Long> = long("cache_nonce").default(1L)
    internal val ownerRevision: Column<Long> = long("owner_revision").default(0L)
    internal val ownerLeaseId: Column<String?> = text("owner_lease_id").nullable()
    public val cwdEnvironment: Column<String> = text("cwd_environment")
    public val cwdPath: Column<String> = text("cwd_path")
    public val providerConfig: Column<AgentProviderConfig> = registerColumn("provider_config", AgentProviderConfigColumnType())

    override val primaryKey: PrimaryKey = PrimaryKey(agentId)
}

internal object AgentControlSettlementsTable : Table("agent_control_settlements") {
    val agentId = integer("agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    val commandId = text("command_id")
    val payloadFingerprint = text("payload_fingerprint")
    val resultJson = text("result_json")
    val createdAt = instantWithTimeZone("created_at")

    override val primaryKey: PrimaryKey = PrimaryKey(agentId, commandId)
}

/** Canonical Exposed table mapping for `agent_commits`. */
public object AgentCommitsTable : Table("agent_commits") {
    public val agentId: Column<Int> =
        integer("agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    public val commitIndex: Column<Int> = integer("commit_index")
    public val type: Column<String> = text("type")
    public val createdAt: Column<Instant> = instantWithTimeZone("created_at")
    public val payloadJson: Column<String> = text("payload_json").withDefinition("COMPRESSION lz4")

    override val primaryKey: PrimaryKey = PrimaryKey(agentId, commitIndex, type)
}

/** Read-only catalog projection for all top-level sessions (Responses and ACP). */
public object SessionCatalogViewTable : Table("session_catalog_view") {
    public val rootAgentId: Column<Int> = integer("root_agent_id")
    public val cwdEnvironment: Column<String> = text("cwd_environment")
    public val cwdPath: Column<String> = text("cwd_path")
    public val providerConfig: Column<AgentProviderConfig> = registerColumn("provider_config", AgentProviderConfigColumnType())
    public val name: Column<String?> = text("name").nullable()
    public val archived: Column<Boolean> = bool("archived")
    public val createdAt: Column<Instant?> = instantWithTimeZone("created_at").nullable()
    public val updatedAt: Column<Instant?> = instantWithTimeZone("updated_at").nullable()
}

/** Pure derived catalog table for all top-level root sessions (`responses` and `acp`). */
public object SessionsTable : Table("sessions") {
    public val rootAgentId: Column<Int> = integer("root_agent_id")
    public val cwdEnvironment: Column<String> = text("cwd_environment")
    public val cwdPath: Column<String> = text("cwd_path")
    public val name: Column<String?> = text("name").nullable()
    public val archived: Column<Boolean> = bool("archived").default(false)
    public val createdAt: Column<Instant?> = instantWithTimeZone("created_at").nullable()
    public val updatedAt: Column<Instant?> = instantWithTimeZone("updated_at").nullable()
    public val manuallyRenamed: Column<Boolean> = bool("manually_renamed").default(false)

    override val primaryKey: PrimaryKey = PrimaryKey(rootAgentId)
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

/** Canonical Exposed table mapping for `schedules`. */
public object SchedulesTable : Table("schedules") {
    public val scheduleId: Column<Long> = long("schedule_id").autoIncrement()
    public val rootAgentId: Column<Int> = integer("root_agent_id").references(SessionsTable.rootAgentId, onDelete = ReferenceOption.CASCADE)
    public val triggerAt: Column<Instant?> = instantWithTimeZone("trigger_at").nullable()
    public val cron: Column<String?> = text("cron").nullable()
    public val description: Column<String> = text("description")
    public val createdAt: Column<Instant> = instantWithTimeZone("created_at")

    override val primaryKey: PrimaryKey = PrimaryKey(scheduleId)
}

/**
 * Canonical Exposed table mapping for private runtime projection `agent_await_deadlines`.
 *
 * Stores at most one active armed `await_event` deadline per `agent_id` so startup and resync
 * execute a single O(active rows) SELECT instead of scanning historical `unstable_snapshot` commits.
 */
public object AgentAwaitDeadlinesTable : Table("agent_await_deadlines") {
    public val agentId: Column<Int> =
        integer("agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    public val snapshotCommitIndex: Column<Int> = integer("snapshot_commit_index")
    public val callId: Column<String> = text("call_id")
    public val deadline: Column<Instant> = instantWithTimeZone("deadline")

    override val primaryKey: PrimaryKey = PrimaryKey(agentId)
}
