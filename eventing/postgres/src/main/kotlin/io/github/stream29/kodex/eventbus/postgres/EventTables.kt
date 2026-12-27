package io.github.stream29.kodex.eventbus.postgres

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTimeColumnType
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.postgresql.util.PGobject
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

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

/** Reads PostgreSQL's authoritative `clock_timestamp()` normalized to microsecond precision. */
public fun JdbcTransaction.pgClockTimestamp(): Instant {
    val jdbc = connection.connection as Connection
    return jdbc.createStatement().use { stmt ->
        stmt.executeQuery("SELECT pg_catalog.clock_timestamp()").use { rs ->
            check(rs.next())
            rs.getObject(1, OffsetDateTime::class.java).toInstant().toKotlinInstant().normalizeToPostgresMicros()
        }
    }
}

public fun quotePostgresIdentifier(identifier: String): String {
    require(identifier.isNotBlank()) { "PostgreSQL identifier must not be blank." }
    require('\u0000' !in identifier) { "PostgreSQL identifier must not contain NUL bytes." }
    return "\"" + identifier.replace("\"", "\"\"") + "\""
}

public class RawJsonbColumnType : ColumnType<String>() {
    override fun sqlType(): String = "JSONB"

    override fun valueFromDB(value: Any): String = value.toString()

    override fun notNullValueToDB(value: String): Any = PGobject().apply {
        type = "jsonb"
        this.value = value
    }
}

public object PendingEventsTable : Table("pending_events") {
    public val eventId: Column<String> = text("event_id")
    public val tenantId: Column<String> = text("tenant_id")
    public val terminalEnvironmentId: Column<String?> = text("terminal_environment_id").nullable()
    public val listeners: Column<List<Int>> = array<Int>("listeners").default(emptyList())
    public val payload: Column<String?> = registerColumn("payload", RawJsonbColumnType()).nullable()
    public val deadline: Column<Instant?> = instantWithTimeZone("deadline").nullable()
    public val createdAt: Column<Instant> = instantWithTimeZone("created_at").databaseGenerated()
    public val updatedAt: Column<Instant> = instantWithTimeZone("updated_at").databaseGenerated()
    override val primaryKey: PrimaryKey = PrimaryKey(eventId)
}

/** Canonical Exposed mapping for pure immediate PG-to-Redis wakeup outbox relay rows. */
public object WakeupOutboxTable : Table("pg_wakeup_outbox") {
    public val id: Column<Long> = long("id").autoIncrement()
    public val agentId: Column<Int> = integer("agent_id")
    public val commandId: Column<String> = text("command_id")
    public val payloadJson: Column<String> = text("payload_json")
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
