package io.github.stream29.kodex.agentstorage.postgres

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTimeColumnType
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

/** Canonical Exposed table mapping for `agents`. */
public object AgentsTable : Table("agents") {
    public val agentId: Column<Int> = integer("agent_id").autoIncrement()
    public val rootAgentId: Column<Int> = integer("root_agent_id")
    public val parentAgentId: Column<Int?> =
        integer("parent_agent_id").references(agentId, onDelete = ReferenceOption.CASCADE).nullable()
    public val completed: Column<Boolean> = bool("completed").default(false)
    public val cacheNonce: Column<Long> = long("cache_nonce").default(1L)

    override val primaryKey: PrimaryKey = PrimaryKey(agentId)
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

/** Canonical Exposed table mapping for `session_catalog_view`. */
public object SessionCatalogViewTable : Table("session_catalog_view") {
    public val rootAgentId: Column<Int> =
        integer("root_agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    public val environmentId: Column<String> = text("environment_id").default(DefaultSessionEnvironmentId)
    public val name: Column<String?> = text("name").nullable()
    public val cwd: Column<String?> = text("cwd").nullable()
    public val createdAt: Column<Instant?> = instantWithTimeZone("created_at").nullable()
    public val updatedAt: Column<Instant?> = instantWithTimeZone("updated_at").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(rootAgentId)
}

/** Canonical Exposed table mapping for `session_groups`. */
public object SessionGroupsTable : Table("session_groups") {
    public val environmentId: Column<String> = text("environment_id").default(DefaultSessionEnvironmentId)
    public val cwdKey: Column<String> = text("cwd_key")
    public val cwd: Column<String?> = text("cwd").nullable()
    public val groupNonce: Column<Long> = long("group_nonce").default(1L)

    override val primaryKey: PrimaryKey = PrimaryKey(environmentId, cwdKey)

    init {
        uniqueIndex(environmentId, cwd)
    }
}

/** Canonical Exposed table mapping for `schedules`. */
public object SchedulesTable : Table("schedules") {
    public val scheduleId: Column<Long> = long("schedule_id").autoIncrement()
    public val agentId: Column<Int> =
        integer("agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    public val triggerAt: Column<Instant> = instantWithTimeZone("trigger_at")
    public val cron: Column<String?> = text("cron").nullable()
    public val description: Column<String> = text("description")
    public val createdAt: Column<Instant> = instantWithTimeZone("created_at")

    override val primaryKey: PrimaryKey = PrimaryKey(scheduleId)
}

/**
 * Canonical Exposed table mapping for private runtime projection `pending_ask_user_deliveries`.
 *
 * Stores only answered-but-undelivered `ask_user` entries so 1 Hz watchdog polling executes a
 * single O(active rows) index scan instead of scanning `agent_commits`.
 */
public object PendingAskUserDeliveriesTable : Table("pending_ask_user_deliveries") {
    public val agentId: Column<Int> =
        integer("agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    public val askId: Column<Int> = integer("ask_id")
    public val answerJson: Column<String> = text("answer_json")
    public val snapshotCommitIndex: Column<Int> = integer("snapshot_commit_index")
    public val entryOrder: Column<Int> = integer("entry_order").default(0)

    override val primaryKey: PrimaryKey = PrimaryKey(agentId, askId)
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
