package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTimeColumnType
import org.postgresql.util.PGobject
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant

/**
 * Rounds an [Instant] half-up to PostgreSQL `TIMESTAMPTZ` microsecond precision so SQL column
 * values and JSON commit payloads match across macOS (µs JVM clock) and Linux (ns JVM clock).
 */
public fun Instant.normalizeToPostgresMicros(): Instant {
    val nanos = nanosecondsOfSecond
    val remainder = nanos % 1_000
    if (remainder == 0) return this
    val rounded = nanos - remainder + if (remainder >= 500) 1_000 else 0
    return if (rounded >= 1_000_000_000) {
        Instant.fromEpochSeconds(epochSeconds + 1, 0)
    } else {
        Instant.fromEpochSeconds(epochSeconds, rounded)
    }
}

/**
 * Exposed column type mapping [kotlin.time.Instant] directly to PostgreSQL `TIMESTAMPTZ`
 * (`TIMESTAMP WITH TIME ZONE`) normalized to PostgreSQL microsecond precision.
 */
public class PostgresInstantColumnType : OffsetDateTimeColumnType<Instant>() {
    override fun toOffsetDateTime(value: Instant): OffsetDateTime {
        val normalized = value.normalizeToPostgresMicros()
        return OffsetDateTime.ofInstant(
            java.time.Instant.ofEpochSecond(normalized.epochSeconds, normalized.nanosecondsOfSecond.toLong()),
            ZoneOffset.UTC,
        )
    }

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

private class RawJsonbColumnType : ColumnType<String>() {
    override fun sqlType(): String = "JSONB"

    override fun valueFromDB(value: Any): String = value.toString()

    override fun notNullValueToDB(value: String): Any = PGobject().apply {
        type = "jsonb"
        this.value = value
    }
}

/** Canonical Exposed table mapping for `agents`. */
public object AgentsTable : Table("agents") {
    public val agentId: Column<Int> = integer("agent_id").autoIncrement()
    public val rootAgentId: Column<Int> = integer("root_agent_id")
    public val parentAgentId: Column<Int?> =
        integer("parent_agent_id").references(agentId, onDelete = ReferenceOption.CASCADE).nullable()
    public val completionStatus: Column<String?> = text("completion_status").nullable()
    public val completionEpoch: Column<Long> = long("completion_epoch").default(0L)
    public val cacheNonce: Column<Long> = long("cache_nonce").default(1L)
    public val turnClock: Column<Long> = long("turn_clock").default(0L)
    public val stoppedThrough: Column<Long> = long("stopped_through").default(0L)
    public val activeLeaseId: Column<String?> = text("active_lease_id").nullable()
    public val frontierKind: Column<String> = text("frontier_kind").default(ExecutionFrontierKind.Empty.wireName)
    public val lastErrorTurnClock: Column<Long?> = long("last_error_turn_clock").nullable()
    public val hasPendingAsk: Column<Boolean> = bool("has_pending_ask").default(false)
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
    public val commitIndex: Column<Int> = integer("commit_index")
    public val ordinal: Column<Int> = integer("ordinal").default(0)
    public val type: Column<String> = text("type")
    public val createdAt: Column<Instant> = instantWithTimeZone("created_at")
    public val payloadJson: Column<String> = text("payload_json").withDefinition("COMPRESSION lz4")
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
    public val frontierIsError: Column<Boolean> = bool("frontier_is_error")
    public val createdAt: Column<Instant?> = instantWithTimeZone("created_at").nullable()
    public val updatedAt: Column<Instant?> = instantWithTimeZone("updated_at").nullable()
}

/** Root session metadata (including the independent title) and derived catalog fields. */
public object SessionsTable : Table("sessions") {
    public val rootAgentId: Column<Int> = integer("root_agent_id")
    public val cwdEnvironment: Column<String> = text("cwd_environment")
    public val cwdPath: Column<String> = text("cwd_path")
    public val name: Column<String?> = text("name").nullable()
    public val archivedAt: Column<Instant?> = instantWithTimeZone("archived_at").nullable()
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

/** Canonical Exposed table mapping for `schedules` (schedule timing lives in `scheduled_jobs`). */
public object SchedulesTable : Table("schedules") {
    public val scheduleId: Column<Long> = long("schedule_id").autoIncrement()
    public val rootAgentId: Column<Int> = integer("root_agent_id").references(SessionsTable.rootAgentId, onDelete = ReferenceOption.CASCADE)
    public val description: Column<String> = text("description")
    public val createdAt: Column<Instant> = instantWithTimeZone("created_at")

    override val primaryKey: PrimaryKey = PrimaryKey(scheduleId)
}

/** Canonical Exposed table mapping for `dynamic_events`. */
public object DynamicEventsTable : Table("dynamic_events") {
    public val eventId: Column<String> = text("event_id")
    public val payloadJson: Column<String?> = text("payload_json").nullable()
    public val occurredAt: Column<Instant?> = instantWithTimeZone("occurred_at").nullable()
    public val deadline: Column<Instant?> = instantWithTimeZone("deadline").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(eventId)
}

/** Canonical Exposed table mapping for `event_awaits`. */
public object EventAwaitsTable : Table("event_awaits") {
    public val awaitId: Column<Long> = long("await_id")
    public val mode: Column<String> = text("mode")
    public val principal: Column<String?> = text("principal").nullable()
    public val hostBinding: Column<String?> = registerColumn("host_binding", RawJsonbColumnType()).nullable()
    public val agentId: Column<Int?> = integer("agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE).nullable()
    public val epoch: Column<Long?> = long("epoch").nullable()
    public val askId: Column<Int?> = integer("ask_id").nullable()
    public val turnClock: Column<Long?> = long("turn_clock").nullable()
    public val leaseId: Column<String?> = text("lease_id").nullable()
    public val promptSeq: Column<Long?> = long("prompt_seq").nullable()
    public val callId: Column<String?> = text("call_id").nullable()
    public val expiresAt: Column<Instant?> = instantWithTimeZone("expires_at").nullable()
    public val attachVersion: Column<Long> = long("attach_version").default(0L)
    public val attachSeq: Column<Long> = long("attach_seq").default(0L)
    public val attachClaimed: Column<Boolean> = bool("attach_claimed").default(false)
    public val attachHandle: Column<String?> = text("attach_handle").nullable()
    public val activeUntil: Column<Instant?> = instantWithTimeZone("active_until").nullable()
    public val attachedUntil: Column<Instant?> = instantWithTimeZone("attached_until").nullable()
    public val resultJson: Column<String?> = text("result_json").nullable()
    public val consumedAt: Column<Instant?> = instantWithTimeZone("consumed_at").nullable()
    public val retainUntil: Column<Instant?> = instantWithTimeZone("retain_until").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(awaitId)
}

/** Canonical Exposed table mapping for `event_interests`. */
public object EventInterestsTable : Table("event_interests") {
    public val eventId: Column<String> = text("event_id").references(DynamicEventsTable.eventId, onDelete = ReferenceOption.RESTRICT)
    public val ownerAgentId: Column<Int?> = integer("owner_agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE).nullable()
    public val awaitId: Column<Long?> = long("await_id").references(EventAwaitsTable.awaitId, onDelete = ReferenceOption.CASCADE).nullable()
    public val ownerEpoch: Column<Long?> = long("owner_epoch").nullable()
    public val position: Column<Int?> = integer("position").nullable()
}

/** Canonical Exposed mapping for pure immediate PG-to-Redis wakeup outbox relay rows. */
public object WakeupOutboxTable : Table("pg_wakeup_outbox") {
    public val id: Column<Long> = long("id").autoIncrement()
    public val agentId: Column<Int> = integer("agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    public val commandId: Column<String> = text("command_id")
    public val payloadJson: Column<String> = text("payload_json")
    public val eventId: Column<String?> = text("event_id").references(DynamicEventsTable.eventId, onDelete = ReferenceOption.RESTRICT).nullable()
    public val claimToken: Column<String?> = text("claim_token").nullable()
    public val claimUntil: Column<Instant?> = instantWithTimeZone("claim_until").nullable()
    public val attempts: Column<Int> = integer("attempts").default(0)
    public val nextAttemptAt: Column<Instant> = instantWithTimeZone("next_attempt_at")
        .defaultExpression(CustomFunction("statement_timestamp", PostgresInstantColumnType()))
    public val notAfterMs: Column<Long?> = long("not_after_ms").nullable()
    public val deadLetterError: Column<String?> = text("dead_letter_error").nullable()
    public val createdAt: Column<Instant> = instantWithTimeZone("created_at")

    init {
        uniqueIndex(agentId, commandId)
    }

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
