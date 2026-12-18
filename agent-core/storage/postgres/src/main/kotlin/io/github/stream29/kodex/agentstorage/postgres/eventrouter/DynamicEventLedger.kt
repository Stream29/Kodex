package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.parseDynamicEventIdOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.LockedAgentMetadata
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.TreeLockMode
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeLocks
import io.github.stream29.kodex.agentstorage.postgres.isTurnStopped
import io.github.stream29.kodex.agentstorage.postgres.latestAskUserEntries
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentIds
import io.github.stream29.kodex.agentstorage.postgres.mergeRowLock
import io.github.stream29.kodex.agentstorage.postgres.mergeTreeLock
import io.github.stream29.kodex.agentstorage.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.agentstorage.postgres.readEffectiveCompletion
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobRef
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.normalizeJobInstant
import io.github.stream29.kodex.scheduler.postgres.withJobs
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.postgresql.util.PGobject
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

public val DefaultOccurredEventRetention: Duration = 24.hours
public val DefaultAwaitResultRetention: Duration = 1.hours

public enum class EventWaitMode(public val wireName: String) {
    Builtin("builtin"),
    Acp("acp"),
    External("external"),
    AskCreator("ask_creator"),
    ;

    public val isManaged: Boolean get() = this == Builtin || this == Acp
    public val isExternalFamily: Boolean get() = this == External || this == AskCreator

    public companion object {
        public fun fromWireName(value: String): EventWaitMode =
            entries.singleOrNull { it.wireName == value }
                ?: error("Unknown event_awaits.mode: '$value'")
    }
}

public data class DynamicEventRow(
    public val eventId: String,
    public val payloadJson: String?,
    public val occurredAt: Instant?,
    public val deadline: Instant?,
) {
    public val isOccurred: Boolean get() = occurredAt != null
    public val isTerminalPreparing: Boolean get() = occurredAt == null && deadline != null && eventId.startsWith("terminal:")
    public val isTerminalPending: Boolean get() = !isOccurred && eventId.startsWith("terminal:")
    public val isPlainPending: Boolean get() = occurredAt == null && deadline == null && payloadJson == null
}

// A stable completion address only holds subscriptions. Even a legacy Occurred row at
// that address is not a result: only the rebound completion-commit fact can win a wait.
private val DynamicEventRow.isWaitOccurrence: Boolean
    get() = isOccurred && parseDynamicEventIdOrNull(eventId) !is DynamicEventId.Completed

internal const val WaitColumns = "await_id, mode, principal, host_binding::text, agent_id, epoch, ask_id, turn_clock, lease_id, prompt_seq, call_id, expires_at, attach_version, attach_seq, attach_handle, active_until, attached_until, result_json, consumed_at, retain_until"

public data class EventAwaitRecord(
    public val awaitId: AwaitId,
    public val mode: EventWaitMode,
    public val principal: String?,
    public val hostBindingJson: String?,
    public val agentId: AgentId?,
    public val epoch: RevertClock?,
    public val askId: AskId?,
    public val turnClock: TurnClock?,
    public val leaseId: String?,
    public val promptSeq: Long?,
    public val callId: String?,
    public val expiresAt: Instant?,
    public val attachVersion: Long,
    public val attachSeq: Long,
    public val attachHandle: String?,
    public val activeUntil: Instant?,
    public val attachedUntil: Instant?,
    public val resultJson: String?,
    public val consumedAt: Instant?,
    public val retainUntil: Instant?,
) {
    public fun decodedOutcomeOrNull(): EventOutcome? =
        resultJson?.let { DynamicEventJson.decodeFromString(EventOutcome.serializer(), it) }
}

public sealed interface EmitDynamicEventResult {
    public data class Transitioned(public val occurredAt: Instant) : EmitDynamicEventResult
    public data class AlreadyOccurred(public val row: DynamicEventRow) : EmitDynamicEventResult
    public data object RetiredOrMissing : EmitDynamicEventResult
    public data class TicketMismatch(public val expected: String?, public val actual: String) : EmitDynamicEventResult
}

public sealed interface WaitResolutionResult {
    public data class Resolved(public val outcome: EventOutcome) : WaitResolutionResult
    public data class AlreadyResolved(public val outcome: EventOutcome) : WaitResolutionResult
    public data object StillPending : WaitResolutionResult
}

/** Command identity for an Owner event steer in `pg_wakeup_outbox` and `:controls`. */
public fun ownerEventCommandId(eventId: String, ownerAgentId: AgentId): String =
    "event:$eventId:${ownerAgentId.value}"

/** Command identity for an initial managed wait delivery in `pg_wakeup_outbox` and `:controls`. */
public fun waitDeliveryCommandId(awaitId: AwaitId): String =
    "wait:${awaitId.value}"

/** Command identity for the single derived retry of an expired initial managed wait delivery. */
public fun waitRetryCommandId(awaitId: AwaitId, originalRowId: Long): String =
    "wait-retry:${awaitId.value}:$originalRowId"

/** Parses `<awaitId>` from `wait:<awaitId>` (initial managed wait command only). */
public fun parseInitialWaitCommandIdOrNull(commandId: String): AwaitId? {
    if (!commandId.startsWith("wait:")) return null
    val rest = commandId.removePrefix("wait:")
    val value = rest.toLongOrNull() ?: return null
    return if (value > 0L && rest == value.toString()) AwaitId(value) else null
}

/** Parses `(awaitId, originalRowId)` from `wait-retry:<awaitId>:<origRowId>`. */
public fun parseWaitRetryCommandIdOrNull(commandId: String): Pair<AwaitId, Long>? {
    if (!commandId.startsWith("wait-retry:")) return null
    val parts = commandId.removePrefix("wait-retry:").split(':')
    if (parts.size != 2) return null
    val awaitVal = parts[0].toLongOrNull() ?: return null
    val rowId = parts[1].toLongOrNull() ?: return null
    if (awaitVal <= 0L || rowId <= 0L || parts[0] != awaitVal.toString() || parts[1] != rowId.toString()) return null
    return AwaitId(awaitVal) to rowId
}

/** Allocates an address in the creator's namespace, independently of the recipient of exit notifications. */
public fun JdbcTransaction.allocateTerminalRef(schema: String, creator: AgentId? = null): EnvironmentTerminalRef {
    if (creator == null) return EnvironmentTerminalRef.forCli(nextNonCyclicSequence(schema, "terminal_ref_seq"))
    val jdbc = connection.connection as Connection
    val sequence = jdbc.prepareStatement(
        """
        UPDATE agents SET terminal_session_clock = terminal_session_clock + 1
        WHERE agent_id = ? AND terminal_session_clock < 9223372036854775807
        RETURNING terminal_session_clock
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, creator.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) throw DynamicEventException(
                DynamicEventErrorCode.GenerationExhausted, "Agent $creator terminal sequence is exhausted.",
            )
            rs.getLong(1)
        }
    }
    return EnvironmentTerminalRef.forAgent(creator.value, sequence)
}

/** Allocates a Home-monotonic positive [AwaitId] from `<schema>.event_await_id_seq` (NO CYCLE). */
public fun JdbcTransaction.allocateAwaitId(schema: String): AwaitId =
    AwaitId(nextNonCyclicSequence(schema, "event_await_id_seq"))

private fun JdbcTransaction.nextNonCyclicSequence(schema: String, sequenceName: String): Long {
    val jdbc = connection.connection as Connection
    val qualified = "${quotePostgresIdentifier(schema)}.${quotePostgresIdentifier(sequenceName)}"
    return try {
        jdbc.prepareStatement("SELECT pg_catalog.nextval(?::regclass)").use { stmt ->
            stmt.setString(1, qualified)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }
    } catch (error: SQLException) {
        if (error.sqlState == "2200H") {
            throw DynamicEventException(
                DynamicEventErrorCode.GenerationExhausted,
                "Sequence '$qualified' is exhausted.",
            )
        }
        throw error
    }
}

/** Inserts a plain Pending `dynamic_events` row if absent. */
public fun JdbcTransaction.ensurePendingDynamicEventInTx(eventId: String) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        "INSERT INTO dynamic_events (event_id) VALUES (?) ON CONFLICT (event_id) DO NOTHING",
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.executeUpdate()
    }
}

/** A running terminal retains the dispatch identity after the preparation deadline is cleared. */
@Serializable
public data class TerminalRunningPayload(
    @SerialName("dispatch_ticket") public val dispatchTicket: String,
    @SerialName("environment_id") public val environmentId: String,
    @SerialName("owner_agent_id") public val ownerAgentId: AgentId? = null,
    @SerialName("root_agent_id") public val rootAgentId: AgentId? = null,
    @SerialName("notify_on_exit") public val notifyOnExit: Boolean = false,
    @SerialName("call_id") public val callId: String? = null,
)

public sealed interface DynamicTerminalEventState {
    public data class Preparing(public val payload: TerminalPreparingPayload, public val deadline: Instant?) : DynamicTerminalEventState
    public data class Running(public val payload: TerminalRunningPayload) : DynamicTerminalEventState
    public data class Occurred(public val payloadJson: String?, public val occurredAt: Instant?) : DynamicTerminalEventState
    public data class Retired(public val reason: String?) : DynamicTerminalEventState
}

public suspend fun PostgresDatabase.readDynamicTerminalState(ref: EnvironmentTerminalRef): DynamicTerminalEventState? =
    suspendTransaction {
        val key = DynamicEventId.Exited(ref).encode()
        val row = readDynamicEventsUnlocked(connection.connection as Connection, listOf(key))[key]
            ?: return@suspendTransaction null
        when {
            row.isOccurred -> DynamicTerminalEventState.Occurred(row.payloadJson, row.occurredAt)
            row.payloadJson == null -> DynamicTerminalEventState.Retired("Missing dispatch ticket")
            row.isTerminalPreparing -> DynamicTerminalEventState.Preparing(
                DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), row.payloadJson), row.deadline,
            )
            else -> DynamicTerminalEventState.Running(
                DynamicEventJson.decodeFromString(TerminalRunningPayload.serializer(), row.payloadJson),
            )
        }
    }

public fun JdbcTransaction.confirmTerminalStartedInTx(ref: EnvironmentTerminalRef, dispatchTicket: String): Boolean {
    val key = DynamicEventId.Exited(ref).encode()
    val row = lockDynamicEventsAscending(listOf(key))[key] ?: return false
    if (row.isOccurred) return true
    val raw = row.payloadJson ?: return false
    val ticket = DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), raw)
    if (ticket.dispatchTicket != dispatchTicket || dispatchTicket.isBlank()) return false
    if (!row.isTerminalPreparing) return true
    val running = TerminalRunningPayload(
        dispatchTicket, ticket.environmentId, ticket.ownerAgentId, ticket.rootAgentId, ticket.notifyOnExit, ticket.callId,
    )
    return (connection.connection as Connection).prepareStatement(
        "UPDATE dynamic_events SET payload_json = ?, deadline = NULL WHERE event_id = ? AND occurred_at IS NULL",
    ).use { stmt ->
        stmt.setString(1, DynamicEventJson.encodeToString(TerminalRunningPayload.serializer(), running))
        stmt.setString(2, key)
        stmt.executeUpdate() == 1
    }
}

public suspend fun confirmTerminalStartedInPg(
    database: PostgresDatabase,
    ref: EnvironmentTerminalRef,
    dispatchTicket: String,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): Boolean = database.suspendTransaction(dispatcher) { confirmTerminalStartedInTx(ref, dispatchTicket) }

public fun JdbcTransaction.insertTerminalPreparingEventInTx(
    ref: EnvironmentTerminalRef,
    payload: TerminalPreparingPayload,
    deadline: Instant,
) {
    val eventId = DynamicEventId.Exited(ref).encode()
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        INSERT INTO dynamic_events (event_id, payload_json, occurred_at, deadline)
        VALUES (?, ?, NULL, ?)
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.setString(2, DynamicEventJson.encodeToString(TerminalPreparingPayload.serializer(), payload))
        stmt.setObject(3, deadline.normalizeToPostgresMicros().toJavaInstant().atOffset(ZoneOffset.UTC))
        stmt.executeUpdate()
    }
}

/** Registers an Owner interest on [eventId] for [ownerAgentId] with optional [ownerEpoch]. */
public fun JdbcTransaction.registerOwnerInterestInTx(
    eventId: String,
    ownerAgentId: AgentId,
    ownerEpoch: RevertClock? = null,
) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        INSERT INTO event_interests (event_id, owner_agent_id, await_id, owner_epoch, position)
        VALUES (?, ?, NULL, ?, NULL)
        ON CONFLICT (event_id, owner_agent_id, await_id) DO NOTHING
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.setInt(2, ownerAgentId.value)
        if (ownerEpoch != null) stmt.setLong(3, ownerEpoch.value) else stmt.setNull(3, Types.BIGINT)
        stmt.executeUpdate()
    }
}

/** Locks the requested `dynamic_events` rows strictly in `event_id COLLATE "C"` ascending order (Level 6). */
public fun JdbcTransaction.lockDynamicEventsAscending(eventIds: Collection<String>): Map<String, DynamicEventRow> {
    if (eventIds.isEmpty()) return emptyMap()
    val sorted = eventIds.toSet().sorted()
    val jdbc = connection.connection as Connection
    val array = jdbc.createArrayOf("text", sorted.toTypedArray())
    return try {
        jdbc.prepareStatement(
            """
            SELECT event_id, payload_json, occurred_at, deadline
            FROM dynamic_events
            WHERE event_id = ANY(?)
            ORDER BY event_id COLLATE "C" ASC
            FOR UPDATE
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val row = DynamicEventRow(
                            eventId = rs.getString(1),
                            payloadJson = rs.getString(2),
                            occurredAt = rs.getObject(3, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                            deadline = rs.getObject(4, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                        )
                        put(row.eventId, row)
                    }
                }
            }
        }
    } finally {
        array.free()
    }
}

/** Locks the requested `event_awaits` rows strictly in ascending `await_id` order (Level 5). */
public fun JdbcTransaction.lockEventAwaitsAscending(awaitIds: Collection<AwaitId>): Map<AwaitId, EventAwaitRecord> {
    if (awaitIds.isEmpty()) return emptyMap()
    val sorted = awaitIds.mapTo(LinkedHashSet()) { it.value }.sorted()
    val jdbc = connection.connection as Connection
    val array = jdbc.createArrayOf("int8", sorted.toTypedArray())
    return try {
        jdbc.prepareStatement(
            """
            SELECT $WaitColumns
            FROM event_awaits
            WHERE await_id = ANY(?)
            ORDER BY await_id ASC
            FOR UPDATE
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val record = rs.readEventAwaitRecord()
                        put(record.awaitId, record)
                    }
                }
            }
        }
    } finally {
        array.free()
    }
}

/**
 * Emits a dynamic event fact (`Pending/Preparing -> Occurred`) inside the caller's transaction.
 *
 * Lock contract (§四.1):
 * - Caller MUST ALREADY hold Level 1–2 locks for the emitter and any same-tree Owner (for terminal
 *   exits, the caller pre-locks the terminal's single Owner tree + Owner agent before calling emit).
 * - This function ONLY acquires Level 6 (`dynamic_events`), Level 7 (`event_interests` Owner rows),
 *   and Level 8 (`pg_wakeup_outbox` for same-tree Owner), then calls `pg_notify`.
 * - NEVER locks `event_awaits`, NEVER inspects or locks cross-tree agents, and NEVER removes Wait rows.
 */
public fun JdbcTransaction.emitDynamicEventInTx(
    schema: String,
    eventId: String,
    payload: DynamicEventRecordPayload,
    now: Instant,
    allowInsertOnEmit: Boolean = true,
    expectedDispatchTicket: String? = null,
    epochlessOwnerSteer: Boolean = false,
    ownerTargetEpochOverride: RevertClock? = null,
    eventRetention: Duration = DefaultOccurredEventRetention,
): EmitDynamicEventResult {
    val jdbc = connection.connection as Connection
    if (allowInsertOnEmit) {
        ensurePendingDynamicEventInTx(eventId)
    }
    val row = lockDynamicEventsAscending(listOf(eventId))[eventId]
        ?: return EmitDynamicEventResult.RetiredOrMissing
    if (row.isOccurred) {
        return EmitDynamicEventResult.AlreadyOccurred(row)
    }
    if (row.isTerminalPending && row.payloadJson != null) {
        val preparing = DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), row.payloadJson)
        if (expectedDispatchTicket.isNullOrBlank() || preparing.dispatchTicket != expectedDispatchTicket) {
            return EmitDynamicEventResult.TicketMismatch(expectedDispatchTicket, preparing.dispatchTicket)
        }
    }

    val occurredAt = now.normalizeToPostgresMicros()
    val deadline = (occurredAt + eventRetention).normalizeToPostgresMicros()

    // Read Owner interest(s) on this event (Level 7) BEFORE freezing payload_json and clearing them.
    val owners = jdbc.prepareStatement(
        "SELECT owner_agent_id, owner_epoch FROM event_interests WHERE event_id = ? AND owner_agent_id IS NOT NULL ORDER BY owner_agent_id ASC",
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    val agentId = AgentId(rs.getInt(1))
                    val epoch = rs.getLong(2).let { if (rs.wasNull()) null else RevertClock(it) }
                    add(agentId to epoch)
                }
            }
        }
    }

    val matchingOwner = payload.ownerAgentId?.let { expectedOwner ->
        owners.singleOrNull { it.first == expectedOwner }
    }
    val ownerSteerable = if (matchingOwner != null) payload.toOwnerSteerableOrNull() else null
    val effectiveOwner = if (matchingOwner != null && ownerSteerable != null) matchingOwner.first else null
    val frozenPayload = if (payload.ownerAgentId == effectiveOwner) payload else payload.copy(ownerAgentId = effectiveOwner)
    val encodedPayload = DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), frozenPayload)

    jdbc.prepareStatement(
        "UPDATE dynamic_events SET payload_json = ?, occurred_at = ?, deadline = ? WHERE event_id = ? AND occurred_at IS NULL",
    ).use { stmt ->
        stmt.setString(1, encodedPayload)
        stmt.setObject(2, occurredAt.toJavaInstant().atOffset(ZoneOffset.UTC))
        stmt.setObject(3, deadline.toJavaInstant().atOffset(ZoneOffset.UTC))
        stmt.setString(4, eventId)
        check(stmt.executeUpdate() == 1) { "Failed to transition dynamic_events('$eventId') to Occurred." }
    }

    if (matchingOwner != null && ownerSteerable != null) {
        val targetEpoch: RevertClock? = when {
            epochlessOwnerSteer -> null
            ownerTargetEpochOverride != null -> ownerTargetEpochOverride
            matchingOwner.second != null -> matchingOwner.second
            else -> jdbc.prepareStatement("SELECT revert_clock FROM agents WHERE agent_id = ?").use { stmt ->
                stmt.setInt(1, matchingOwner.first.value)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) RevertClock(rs.getLong(1)) else null
                }
            }
        }
        val command = TurnControl.Steer(
            commandId = ownerEventCommandId(eventId, matchingOwner.first),
            targetEpoch = targetEpoch,
            events = listOf(ownerSteerable),
            sourceEventId = eventId,
            ownerAgentId = matchingOwner.first,
        )
        insertWakeupOutboxInTx(
            schema = schema,
            agentId = matchingOwner.first,
            command = command,
            eventId = eventId,
            createdAt = occurredAt,
        )
    }

    if (owners.isNotEmpty()) {
        jdbc.prepareStatement(
            "DELETE FROM event_interests WHERE event_id = ? AND owner_agent_id IS NOT NULL",
        ).use { stmt ->
            stmt.setString(1, eventId)
            stmt.executeUpdate()
        }
    }

    jdbc.pgNotifyChannel(dynamicEventsChannel(schema))
    return EmitDynamicEventResult.Transitioned(occurredAt)
}

/** Inserts one immediate wakeup row into `pg_wakeup_outbox` and sends `pg_notify`. */
public fun JdbcTransaction.insertWakeupOutboxInTx(
    schema: String,
    agentId: AgentId,
    command: TurnControl,
    eventId: String? = null,
    createdAt: Instant? = null,
) {
    val jdbc = connection.connection as Connection
    val encoded = TurnControlJson.encodeToString(TurnControl.serializer(), command)
    jdbc.prepareStatement(
        """
        INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, event_id, created_at)
        VALUES (?, ?, ?, ?, COALESCE(?, statement_timestamp()))
        ON CONFLICT (agent_id, command_id) DO NOTHING
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.setString(2, command.commandId)
        stmt.setString(3, encoded)
        if (eventId != null) stmt.setString(4, eventId) else stmt.setNull(4, Types.VARCHAR)
        if (createdAt != null) {
            stmt.setObject(5, createdAt.normalizeToPostgresMicros().toJavaInstant().atOffset(ZoneOffset.UTC))
        } else {
            stmt.setNull(5, Types.TIMESTAMP_WITH_TIMEZONE)
        }
        stmt.executeUpdate()
    }
    jdbc.pgNotifyChannel(outboxReadyChannel(schema))
}

/**
 * Deletes any pending or dead-letter `pg_wakeup_outbox` obligations belonging to managed wait
 * `(agentId, awaitId)` (the original and its exact derived retry). Call ONLY when [awaitId]
 * is durably consumed or terminated!
 */
public fun JdbcTransaction.cleanupWaitOutboxObligationsInTx(agentId: AgentId, awaitId: AwaitId) {
    cleanupWaitOutboxObligationsInTx(agentId, listOf(awaitId))
}

internal fun JdbcTransaction.cleanupWaitOutboxObligationsInTx(agentId: AgentId, awaitIds: Collection<AwaitId>) {
    if (awaitIds.isEmpty()) return
    val jdbc = connection.connection as Connection
    val initial = jdbc.createArrayOf("text", awaitIds.map(::waitDeliveryCommandId).toTypedArray())
    try {
        // The original remains until consumption. Lock both generations globally in outbox id order.
        jdbc.prepareStatement(
            """
            WITH originals AS (
                SELECT id, command_id FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id = ANY(?)
            ), locked AS (
                SELECT o.id FROM pg_wakeup_outbox o
                JOIN originals i ON o.command_id IN (i.command_id, 'wait-retry:' || substr(i.command_id, 6) || ':' || i.id)
                WHERE o.agent_id = ? ORDER BY o.id ASC FOR UPDATE OF o
            )
            DELETE FROM pg_wakeup_outbox WHERE id IN (SELECT id FROM locked)
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, agentId.value)
            stmt.setArray(2, initial)
            stmt.setInt(3, agentId.value)
            stmt.executeUpdate()
        }
    } finally {
        initial.free()
    }
}

/**
 * Unified wait-closure helper (§五.1 item 2):
 * - Caller MUST ALREADY hold Level 5 locks on [awaitIds] AND Level 6 locks on all target events
 *   (including each wait's private `await:<id>:timeout`).
 * - Removes all `event_interests` rows for [awaitIds] (Level 7).
 * - Precisely deletes unoccurred private `await:<id>:timeout` Pending shells when 0 interests and 0
 *   outbox rows remain; leaves occurred private timeouts for `CollectEvents` GC.
 * - Optionally deletes explicitly retired plain Pending shells (`occurred_at IS NULL AND deadline IS NULL`)
 *   whose last interest & outbox reference was removed.
 * - Cancels L0 `ExpireAwait` jobs in strictly ascending `(kind C, job_key C)` order (Level 9) ONLY
 *   when [cancelExpiryJob] is `true` (NEVER when called from inside `ExpireAwait`'s own firing effect!).
 */
public fun JdbcTransaction.closeWaitsBatchInTx(
    awaitIds: Collection<AwaitId>,
    cancelExpiryJob: Boolean = true,
    retiredPlainPendingEventIds: Set<String> = emptySet(),
) {
    if (awaitIds.isEmpty()) return
    val distinctAwaitIds = awaitIds.toSet().sortedBy { it.value }
    val jdbc = connection.connection as Connection

    val idArray = jdbc.createArrayOf("int8", distinctAwaitIds.map { it.value }.toTypedArray())
    try {
        jdbc.prepareStatement("DELETE FROM event_interests WHERE await_id = ANY(?)").use { stmt ->
            stmt.setArray(1, idArray)
            stmt.executeUpdate()
        }
    } finally {
        idArray.free()
    }

    val privateTimeoutIds = distinctAwaitIds.map { DynamicEventId.Timeout(it).encode() }
    val candidateCleanups = (privateTimeoutIds + retiredPlainPendingEventIds).toSet().sorted()
    if (candidateCleanups.isNotEmpty()) {
        val cleanupArray = jdbc.createArrayOf("text", candidateCleanups.toTypedArray())
        try {
            jdbc.prepareStatement(
                """
                DELETE FROM dynamic_events d
                WHERE d.event_id = ANY(?)
                  AND d.occurred_at IS NULL
                  AND d.deadline IS NULL
                  AND NOT EXISTS (SELECT 1 FROM event_interests i WHERE i.event_id = d.event_id)
                  AND NOT EXISTS (SELECT 1 FROM pg_wakeup_outbox o WHERE o.event_id = d.event_id)
                """.trimIndent(),
            ).use { stmt ->
                stmt.setArray(1, cleanupArray)
                stmt.executeUpdate()
            }
        } finally {
            cleanupArray.free()
        }
    }

    if (cancelExpiryJob) cancelWaitExpiryJobs(distinctAwaitIds)
}

internal fun JdbcTransaction.cancelWaitExpiryJobs(ids: Collection<AwaitId>) {
    val sortedRefs = ids.map { ExpireAwaitJob.ref(it.value) }
        .sortedBy { it.key.value }
    withJobs {
        for (ref in sortedRefs) {
            cancelIfPresent(ref)
        }
    }
}

/**
 * Single shared winner-resolution function (§五.1 item 2) used by:
 * - Independent Wait Consumer (`mode IN ('builtin', 'acp')`)
 * - `ExpireAwait` L0 job (`cancelExpiryJob = false`)
 * - Direct consumption inside `TurnRunner.settleAwaits` (`directConsume = true`)
 * - Retirement transactions (`retiredEvent != null`)
 *
 * Precondition: Caller holds strict total-order locks on Receiver Tree (Level 1), Receiver Agent
 * (Level 2), [wait] (`event_awaits`, Level 5), and ALL competing targets of [wait] (including
 * `await:<id>:timeout`, Level 6, in `COLLATE "C"` order).
 */
public fun JdbcTransaction.resolveWaitInTx(
    schema: String,
    wait: EventAwaitRecord,
    lockedEvents: Map<String, DynamicEventRow>,
    now: Instant,
    timedOut: Boolean = false,
    retiredEvent: Pair<String, String>? = null,
    deliveryFailedReason: String? = null,
    directConsume: Boolean = false,
    cancelExpiryJob: Boolean = true,
    retiredPlainPendingEventIds: Set<String> = emptySet(),
    acpControlEncoder: ((EventAwaitRecord, EventOutcome) -> TurnControl)? = ::defaultAcpControlEncoder,
    eventRetention: Duration = DefaultOccurredEventRetention,
    awaitRetention: Duration = DefaultAwaitResultRetention,
): WaitResolutionResult {
    wait.decodedOutcomeOrNull()?.let { existing ->
        return WaitResolutionResult.AlreadyResolved(existing)
    }

    val jdbc = connection.connection as Connection
    val interests = jdbc.prepareStatement(
        "SELECT position, event_id FROM event_interests WHERE await_id = ? ORDER BY position ASC",
    ).use { stmt ->
        stmt.setLong(1, wait.awaitId.value)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(rs.getInt(1) to rs.getString(2))
            }
        }
    }

    // Real facts (position > 0) ALWAYS win over timeout/retirement/delivery_failed if already occurred.
    var winner: EventOutcome? = null
    for ((position, eventId) in interests) {
        if (position <= 0) continue
        // Completion may have rebound the interest between target discovery and
        // acquiring its stable-address lock. The newly visible occurrence is
        // immutable and cannot be collected while this interest still references it.
        val ev = lockedEvents[eventId] ?: if (eventId.startsWith("completion-commit:")) {
            readDynamicEventsUnlocked(jdbc, listOf(eventId))[eventId]
        } else null
        if (ev == null) continue
        if (ev.isWaitOccurrence && ev.payloadJson != null && ev.occurredAt != null) {
            val decoded = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), ev.payloadJson)
            winner = EventOutcome.Occurred(
                eventId = if (ev.eventId.startsWith("completion-commit:") && decoded.body is DynamicEventBody.SubagentCompleted) {
                    DynamicEventId.Completed(decoded.body.childAgentId).encode()
                } else ev.eventId,
                occurredAt = ev.occurredAt,
                payloadJson = ev.payloadJson,
                ownerAgentId = decoded.ownerAgentId,
            )
            break
        }
    }

    val resolvedAt = now.normalizeToPostgresMicros()
    if (winner == null) {
        val timeoutEventId = DynamicEventId.Timeout(wait.awaitId).encode()
        val hasTimeoutInterest = interests.any { it.first == 0 && it.second == timeoutEventId }
        val timeoutAlreadyOccurred = lockedEvents[timeoutEventId]?.occurredAt
        val effectiveTimedOut = timedOut ||
            timeoutAlreadyOccurred != null ||
            (wait.expiresAt != null && resolvedAt >= wait.expiresAt)

        winner = when {
            retiredEvent != null -> EventOutcome.Retired(retiredEvent.first, retiredEvent.second)
            deliveryFailedReason != null -> EventOutcome.DeliveryFailed(deliveryFailedReason)
            effectiveTimedOut && (hasTimeoutInterest || wait.expiresAt != null || timedOut) -> {
                val occurredAt = if (timeoutAlreadyOccurred != null) {
                    timeoutAlreadyOccurred
                } else {
                    val timeoutPayload = DynamicEventRecordPayload(
                        ownerAgentId = null,
                        authScope = DynamicEventAuthScope(
                            agentId = wait.agentId,
                            creatorPrincipal = wait.principal,
                        ),
                        body = DynamicEventBody.AwaitTimeout(wait.awaitId),
                    )
                    when (
                        val emitted = emitDynamicEventInTx(
                            schema = schema,
                            eventId = timeoutEventId,
                            payload = timeoutPayload,
                            now = resolvedAt,
                            allowInsertOnEmit = true,
                            eventRetention = eventRetention,
                        )
                    ) {
                        is EmitDynamicEventResult.Transitioned -> emitted.occurredAt
                        is EmitDynamicEventResult.AlreadyOccurred -> checkNotNull(emitted.row.occurredAt)
                        else -> resolvedAt
                    }
                }
                EventOutcome.TimedOut(timeoutEventId, occurredAt)
            }
            else -> null
        }
    }

    if (winner == null) return WaitResolutionResult.StillPending

    val encodedOutcome = DynamicEventJson.encodeToString(EventOutcome.serializer(), winner)
    val retainUntil = (resolvedAt + awaitRetention).normalizeToPostgresMicros()

    when {
        directConsume -> {
            require(wait.mode.isManaged) { "directConsume applies only to managed waits, not ${wait.mode}." }
            jdbc.prepareStatement(
                """
                UPDATE event_awaits
                SET result_json = ?, consumed_at = ?, retain_until = ?
                WHERE await_id = ? AND result_json IS NULL
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, encodedOutcome)
                stmt.setObject(2, resolvedAt.toJavaInstant().atOffset(ZoneOffset.UTC))
                stmt.setObject(3, retainUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
                stmt.setLong(4, wait.awaitId.value)
                check(stmt.executeUpdate() == 1) { "Failed to directly consume event_awaits(${wait.awaitId.value})." }
            }
            cleanupWaitOutboxObligationsInTx(checkNotNull(wait.agentId), wait.awaitId)
            closeWaitsBatchInTx(
                listOf(wait.awaitId),
                cancelExpiryJob = cancelExpiryJob,
                retiredPlainPendingEventIds = retiredPlainPendingEventIds,
            )
        }
        wait.mode.isExternalFamily -> {
            jdbc.prepareStatement(
                """
                UPDATE event_awaits
                SET result_json = ?, retain_until = ?, attach_handle = NULL, active_until = NULL, attached_until = NULL
                WHERE await_id = ? AND result_json IS NULL
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, encodedOutcome)
                stmt.setObject(2, retainUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
                stmt.setLong(3, wait.awaitId.value)
                check(stmt.executeUpdate() == 1) { "Failed to freeze external event_awaits(${wait.awaitId.value})." }
            }
            closeWaitsBatchInTx(
                listOf(wait.awaitId),
                cancelExpiryJob = cancelExpiryJob,
                retiredPlainPendingEventIds = retiredPlainPendingEventIds,
            )
            jdbc.pgNotifyChannel(dynamicEventsChannel(schema))
        }
        else -> {
            // Managed wait resolved out-of-band (Wait consumer, ExpireAwait, or retirement):
            // freeze result_json with consumed_at=NULL, retain_until=NULL, close Wait interests/expiry,
            // and insert unique `wait:<awaitId>` outbox row with event_id=NULL (no FK to retired event).
            jdbc.prepareStatement(
                """
                UPDATE event_awaits
                SET result_json = ?
                WHERE await_id = ? AND result_json IS NULL
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, encodedOutcome)
                stmt.setLong(2, wait.awaitId.value)
                check(stmt.executeUpdate() == 1) { "Failed to freeze managed event_awaits(${wait.awaitId.value})." }
            }
            closeWaitsBatchInTx(
                listOf(wait.awaitId),
                cancelExpiryJob = cancelExpiryJob,
                retiredPlainPendingEventIds = retiredPlainPendingEventIds,
            )
            val agentId = checkNotNull(wait.agentId)
            val control = wait.deliveryControl(winner, waitDeliveryCommandId(wait.awaitId), acpControlEncoder)
            insertWakeupOutboxInTx(
                schema = schema,
                agentId = agentId,
                command = control,
                eventId = null,
                createdAt = resolvedAt,
            )
        }
    }

    return WaitResolutionResult.Resolved(winner)
}

/**
 * Registers a built-in managed wait (`mode = 'builtin'`) inside an already-locked single-agent
 * transaction (caller ALREADY holds Level 1 shared lock on the agent's tree and Level 2 lock on
 * `agents(agentId)`).
 *
 * Used by:
 * - `PendingAwaitIntent` materialization inside `commitIfAt` (timeout-only in L1; explicit targets in L2)
 * - `PendingSpawnTerminal -> PendingSpawnTerminalAwait` (`replacePendingWithTerminalAwaitIfAt`)
 *
 * If any target event is ALREADY `Occurred` when registering, freezes `result_json` immediately,
 * emits `wait:<awaitId>` outbox without creating an unclosed timeout shell or `ExpireAwait` job!
 */
public fun JdbcTransaction.registerBuiltinWaitLockedInTx(
    schema: String,
    agentId: AgentId,
    epoch: RevertClock,
    callId: String,
    targetEventIds: List<String>,
    expiresAt: Instant?,
    now: Instant,
    validatedTargets: List<ValidatedEventRegistration>? = null,
): Pair<AwaitId, EventOutcome?> {
    val normalizedNow = now.normalizeToPostgresMicros()
    val normalizedExpiry = expiresAt?.normalizeToPostgresMicros()
    val awaitId = allocateAwaitId(schema)
    val jdbc = connection.connection as Connection

    // Lock target dynamic_events in Level 6 ascending C order before inspecting.
    val lockedTargets = if (validatedTargets == null) lockDynamicEventsAscending(targetEventIds) else emptyMap()
    var immediateWinner = validatedTargets?.firstReadyOrThrow()
    for (eventId in if (validatedTargets == null) targetEventIds else emptyList()) {
        val row = lockedTargets[eventId]
        if (row != null && row.isWaitOccurrence && row.payloadJson != null && row.occurredAt != null) {
            val decoded = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), row.payloadJson)
            immediateWinner = EventOutcome.Occurred(
                eventId = row.eventId,
                occurredAt = row.occurredAt,
                payloadJson = row.payloadJson,
                ownerAgentId = decoded.ownerAgentId,
            )
            break
        }
    }

    val encodedImmediate = immediateWinner?.let { DynamicEventJson.encodeToString(EventOutcome.serializer(), it) }
    jdbc.prepareStatement(
        """
        INSERT INTO event_awaits (
            await_id, mode, agent_id, epoch, call_id, expires_at,
            attach_version, attach_seq, attach_claimed, result_json
        ) VALUES (?, 'builtin', ?, ?, ?, ?, 0, 0, FALSE, ?)
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, awaitId.value)
        stmt.setInt(2, agentId.value)
        stmt.setLong(3, epoch.value)
        stmt.setString(4, callId)
        if (normalizedExpiry != null) {
            stmt.setObject(5, normalizedExpiry.toJavaInstant().atOffset(ZoneOffset.UTC))
        } else {
            stmt.setNull(5, Types.TIMESTAMP_WITH_TIMEZONE)
        }
        if (encodedImmediate != null) stmt.setString(6, encodedImmediate) else stmt.setNull(6, Types.VARCHAR)
        stmt.executeUpdate()
    }

    if (immediateWinner != null) {
        // Early-arrival fact: freeze result_json immediately and enqueue wait:<awaitId> outbox,
        // leaving zero unclosed timeout shell and zero ExpireAwait job.
        insertWakeupOutboxInTx(
            schema = schema,
            agentId = agentId,
            command = TurnControl.BuiltinAwaitEvent(
                commandId = waitDeliveryCommandId(awaitId),
                targetEpoch = epoch,
                awaitId = awaitId,
                callId = callId,
                outcome = immediateWinner,
            ),
            eventId = null,
            createdAt = normalizedNow,
        )
        return awaitId to immediateWinner
    }

    installWaitInterests(awaitId, normalizedExpiry, targetEventIds, lockedTargets.keys)
    return awaitId to null
}

internal fun JdbcTransaction.installWaitInterests(
    awaitId: AwaitId,
    normalizedExpiry: Instant?,
    targetEventIds: List<String>,
    existing: Set<String>,
) {
    val jdbc = connection.connection as Connection
    // All targets pending: register private timeout (position=0) + explicit targets (position=1..k).
    for (target in targetEventIds.sorted()) {
        if (target !in existing) ensurePendingDynamicEventInTx(target)
    }
    if (normalizedExpiry != null) {
        val timeoutEventId = DynamicEventId.Timeout(awaitId).encode()
        ensurePendingDynamicEventInTx(timeoutEventId)
        jdbc.prepareStatement(
            "INSERT INTO event_interests (event_id, owner_agent_id, await_id, owner_epoch, position) VALUES (?, NULL, ?, NULL, 0)",
        ).use { stmt ->
            stmt.setString(1, timeoutEventId)
            stmt.setLong(2, awaitId.value)
            stmt.executeUpdate()
        }
    }

    for ((idx, eventId) in targetEventIds.withIndex()) {
        jdbc.prepareStatement(
            "INSERT INTO event_interests (event_id, owner_agent_id, await_id, owner_epoch, position) VALUES (?, NULL, ?, NULL, ?)",
        ).use { stmt ->
            stmt.setString(1, eventId)
            stmt.setLong(2, awaitId.value)
            stmt.setInt(3, idx + 1)
            stmt.executeUpdate()
        }
    }

    // Level 9: schedule L0 ExpireAwait job using ceilMicros (`normalizeJobInstant`).
    if (normalizedExpiry != null) {
        val jobDue = normalizeJobInstant(normalizedExpiry)
        withJobs {
            upsert(ExpireAwaitJob, awaitId.value, ScheduleSpec.OneShot(jobDue), Guard.Missing)
        }
    }
}

internal fun List<ValidatedEventRegistration>.firstReadyOrThrow(): EventOutcome.Occurred? {
    firstOrNull { it is ValidatedEventRegistration.Failed }?.let {
        throw DynamicEventException(DynamicEventErrorCode.ScheduleDeadLettered, (it as ValidatedEventRegistration.Failed).reason)
    }
    return firstNotNullOfOrNull { (it as? ValidatedEventRegistration.Ready)?.outcome }
}

/**
 * Full §五.1 item 1 registration & validation helper for arbitrary batches of canonical `event_id`s.
 *
 * Performs:
 * 1. Full batch syntax parse & duplicate detection (`INVALID_EVENT_ID`), rejecting private `await:` targets (`FORBIDDEN`).
 * 2. Caller authorization check (`FORBIDDEN`) via [authorizeTarget] before any mutation.
 * 3. Unlocked pre-read + strict §四.1 lock order (Trees ↑ -> Agents ↑ -> Schedules ↑ -> DynamicEvents C ↑)
 *    with [LockOrderDriftException] on concurrent drift.
 * 4. Top-down §五.1 decision table (exact retained Occurred -> active entity Pending / read-only
 *    restorable terminal state -> `stopped:i` -> current schedule `n` -> `UNISSUED_GENERATION` /
 *    `STALE_GENERATION` / `EVENT_EXPIRED` / `NOT_FOUND`).
 */
public sealed interface ValidatedEventRegistration {
    public data class Ready(public val outcome: EventOutcome.Occurred) : ValidatedEventRegistration
    public data class Pending(public val eventId: String) : ValidatedEventRegistration
    public data class Failed(public val reason: String) : ValidatedEventRegistration
}

public fun interface DynamicEventAuthorizer {
    /**
     * Checks whether the caller may observe [parsedId], given optional frozen [retainedScope] (for
     * already-occurred retained events whose source entity may have been deleted) or live entity
     * root/agent ownership. Must return `false` to reject with `FORBIDDEN`.
     */
    public fun isAuthorized(
        parsedId: DynamicEventId,
        retainedScope: DynamicEventAuthScope?,
        liveRootAgentId: AgentId?,
        liveAgentId: AgentId?,
    ): Boolean
}

public fun JdbcTransaction.validateAndLockDynamicEventTargetsInTx(
    rawEventIds: List<String>,
    authorizer: DynamicEventAuthorizer,
    extraTreeLocks: Map<AgentId, TreeLockMode> = emptyMap(),
    extraAgentLocks: Map<AgentId, RowLockMode> = emptyMap(),
): Pair<Map<String, DynamicEventRow>, List<ValidatedEventRegistration>> {
    val parsed = parseWaitTargets(rawEventIds)
    val locks = lockWaitTargets(parsed, extraTreeLocks, extraAgentLocks)
    return locks.events to validateWaitTargets(parsed, authorizer, locks)
}

internal fun parseWaitTargets(rawEventIds: List<String>): List<Pair<String, DynamicEventId>> {
    val parsed = ArrayList<Pair<String, DynamicEventId>>(rawEventIds.size)
    val seen = HashSet<String>(rawEventIds.size)
    for (raw in rawEventIds) {
        val id = parseDynamicEventIdOrNull(raw)
            ?: throw DynamicEventException(DynamicEventErrorCode.InvalidEventId, "Malformed event_id: '$raw'.")
        if (!seen.add(raw)) {
            throw DynamicEventException(DynamicEventErrorCode.InvalidEventId, "Duplicate event_id in batch: '$raw'.")
        }
        if (id is DynamicEventId.Timeout) {
            throw DynamicEventException(DynamicEventErrorCode.Forbidden, "Private timeout '$raw' cannot be subscribed externally.")
        }
        parsed += raw to id
    }

    return parsed
}

internal class WaitTargetLocks(
    val agents: Map<AgentId, LockedAgentMetadata>,
    val schedules: Map<Long, AgentId>,
    val events: Map<String, DynamicEventRow>,
)

internal fun JdbcTransaction.lockWaitTargets(
    parsed: List<Pair<String, DynamicEventId>>,
    extraTreeLocks: Map<AgentId, TreeLockMode>,
    extraAgentLocks: Map<AgentId, RowLockMode>,
    lockPriorWaits: (JdbcTransaction.() -> Collection<String>)? = null,
): WaitTargetLocks {
    val jdbc = connection.connection as Connection
    // Unlocked pre-read of referenced entities and retained dynamic_events to plan Level 1-6 locks.
    val preReadEvents = readDynamicEventsUnlocked(jdbc, parsed.map { it.first })
    val referencedAgents = LinkedHashSet<AgentId>()
    val referencedSchedules = LinkedHashSet<Long>()
    for ((raw, id) in parsed) {
        when (id) {
            is DynamicEventId.Resolved -> referencedAgents += id.agent
            is DynamicEventId.Completed -> referencedAgents += id.agent
            is DynamicEventId.Stopped -> referencedAgents += id.agent
            is DynamicEventId.Fired -> referencedSchedules += id.scheduleId
            is DynamicEventId.Exited -> {
                val ev = preReadEvents[raw]
                if (ev != null && ev.isTerminalPending && ev.payloadJson != null) {
                    val prep = DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), ev.payloadJson)
                    prep.ownerAgentId?.let { referencedAgents += it }
                }
            }
            is DynamicEventId.Timeout -> Unit
        }
    }

    val scheduleRoots = readScheduleRootsUnlocked(jdbc, referencedSchedules)
    referencedAgents += scheduleRoots.values
    val agentRoots = lookupRootAgentIds(referencedAgents)

    val treeLocks = LinkedHashMap<AgentId, TreeLockMode>(extraTreeLocks)
    for (rootId in agentRoots.values) mergeTreeLock(treeLocks, rootId, TreeLockMode.Shared)
    for (rootId in scheduleRoots.values) mergeTreeLock(treeLocks, rootId, TreeLockMode.Shared)

    // Level 1: Trees ascending.
    acquireSessionTreeLocks(treeLocks)

    // Level 2: Agents ascending.
    val agentLocks = LinkedHashMap<AgentId, RowLockMode>(extraAgentLocks)
    for (agentId in referencedAgents) mergeRowLock(agentLocks, agentId, RowLockMode.KeyShare)
    for ((_, id) in parsed) {
        if (id is DynamicEventId.Completed || id is DynamicEventId.Stopped) {
            val agentId = when (id) {
                is DynamicEventId.Completed -> id.agent
                is DynamicEventId.Stopped -> id.agent
            }
            mergeRowLock(agentLocks, agentId, RowLockMode.NoKeyUpdate)
        }
    }
    val lockedAgents = lockAgentsAscending(agentLocks)
    for ((agentId, meta) in lockedAgents) {
        if (meta.rootAgentId !in treeLocks) {
            throw LockOrderDriftException("Agent $agentId root ${meta.rootAgentId} was not pre-locked.")
        }
    }

    // Level 4: Schedules ascending (FOR KEY SHARE).
    val lockedSchedules = lockSchedulesKeyShareAscending(jdbc, referencedSchedules)
    for ((scheduleId, rootId) in lockedSchedules) {
        if (rootId !in treeLocks) {
            throw LockOrderDriftException("Schedule $scheduleId root $rootId was not pre-locked.")
        }
    }

    // Existing waits precede all competing events, including those of the replacement snapshot.
    val priorTargets = lockPriorWaits?.invoke(this).orEmpty()
    val lockedEvents = lockDynamicEventsAscending(parsed.map { it.first } + priorTargets)
    return WaitTargetLocks(lockedAgents, lockedSchedules, lockedEvents)
}

internal fun JdbcTransaction.validateWaitTargets(
    parsed: List<Pair<String, DynamicEventId>>,
    authorizer: DynamicEventAuthorizer,
    locks: WaitTargetLocks,
): List<ValidatedEventRegistration> {
    val jdbc = connection.connection as Connection
    val lockedAgents = locks.agents
    val lockedSchedules = locks.schedules
    val lockedEvents = locks.events

    val results = ArrayList<ValidatedEventRegistration>(parsed.size)
    for ((raw, id) in parsed) {
        val row = lockedEvents[raw]
        // Row 1: exact retained Occurred fact wins (even after entity deletion), verified against frozen authScope.
        if (row != null && row.isWaitOccurrence && row.payloadJson != null && row.occurredAt != null) {
            val decoded = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), row.payloadJson)
            if (!authorizer.isAuthorized(id, decoded.authScope, decoded.authScope.rootAgentId, decoded.authScope.agentId)) {
                throw DynamicEventException(DynamicEventErrorCode.Forbidden, "Not authorized to observe '$raw'.")
            }
            results += ValidatedEventRegistration.Ready(
                EventOutcome.Occurred(raw, row.occurredAt, row.payloadJson, decoded.ownerAgentId),
            )
            continue
        }

        // Check authorization against live entity before disclosing existence / generation errors where applicable.
        val liveAgent = when (id) {
            is DynamicEventId.Resolved -> lockedAgents[id.agent]
            is DynamicEventId.Completed -> lockedAgents[id.agent]
            is DynamicEventId.Stopped -> lockedAgents[id.agent]
            is DynamicEventId.Fired -> lockedSchedules[id.scheduleId]?.let { lockedAgents[it] }
            is DynamicEventId.Exited -> {
                val prep = row?.takeIf { it.isTerminalPending }?.payloadJson?.let {
                    DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), it)
                }
                prep?.ownerAgentId?.let { lockedAgents[it] }
            }
            is DynamicEventId.Timeout -> null
        }
        val prepScope = row?.takeIf { it.isTerminalPending }?.payloadJson?.let {
            val p = DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), it)
            DynamicEventAuthScope(
                rootAgentId = p.rootAgentId,
                agentId = p.ownerAgentId,
                creatorPrincipal = p.creatorPrincipal,
                environmentId = p.environmentId,
            )
        }
        if (liveAgent != null || prepScope != null) {
            val rootId = liveAgent?.rootAgentId ?: prepScope?.rootAgentId
            val agId = liveAgent?.agentId ?: prepScope?.agentId
            if (!authorizer.isAuthorized(id, prepScope, rootId, agId)) {
                throw DynamicEventException(DynamicEventErrorCode.Forbidden, "Not authorized to observe '$raw'.")
            }
        }

        val outcome = when (id) {
            is DynamicEventId.Exited -> {
                if (row != null && !row.isOccurred) {
                    ValidatedEventRegistration.Pending(raw)
                } else {
                    throw DynamicEventException(DynamicEventErrorCode.NotFound, "Terminal event '$raw' does not exist.")
                }
            }
            is DynamicEventId.Resolved -> {
                val agent = liveAgent ?: throw DynamicEventException(DynamicEventErrorCode.NotFound, "Agent ${id.agent} does not exist.")
                when {
                    id.epoch.value > agent.revertClock.value ->
                        throw DynamicEventException(DynamicEventErrorCode.UnissuedGeneration, "Epoch ${id.epoch.value} not yet issued for agent ${id.agent}.")
                    else -> {
                        val entries = latestAskUserEntries(agent.agentId.value)
                        val entry = entries.singleOrNull { it.askId == id.ask }
                        if (id.epoch.value < agent.revertClock.value &&
                            entry?.answer?.resolvedEpoch != id.epoch && entry?.cancelled?.resolvedEpoch != id.epoch
                        ) throw DynamicEventException(
                            DynamicEventErrorCode.StaleGeneration, "Epoch ${id.epoch.value} is stale for agent ${id.agent}.",
                        )
                        entry
                            ?: throw DynamicEventException(
                                if (id.ask.value > (entries.maxOfOrNull { it.askId.value } ?: 0L)) {
                                    DynamicEventErrorCode.UnissuedGeneration
                                } else {
                                    DynamicEventErrorCode.NotFound
                                },
                                "Ask ${id.ask} not found on agent ${id.agent} epoch ${id.epoch.value}.",
                            )
                        when {
                            entry.isPending -> ValidatedEventRegistration.Pending(raw)
                            entry.answer != null && entry.answer?.resolvedEpoch == id.epoch -> {
                                val ans = checkNotNull(entry.answer)
                                val restored = DynamicEventRecordPayload(
                                    ownerAgentId = null,
                                    authScope = DynamicEventAuthScope(rootAgentId = agent.rootAgentId, agentId = agent.agentId),
                                    body = DynamicEventBody.AskAnswered(
                                        agentId = agent.agentId,
                                        epoch = id.epoch,
                                        askId = id.ask,
                                        questions = entry.questions,
                                        response = ans.response,
                                        answeredAt = ans.answeredAt,
                                    ),
                                )
                                ValidatedEventRegistration.Ready(
                                    EventOutcome.Occurred(
                                        eventId = raw,
                                        occurredAt = ans.answeredAt,
                                        payloadJson = DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), restored),
                                        ownerAgentId = null,
                                    ),
                                )
                            }
                            entry.cancelled != null && entry.cancelled?.resolvedEpoch == id.epoch -> {
                                val canc = checkNotNull(entry.cancelled)
                                val restored = DynamicEventRecordPayload(
                                    ownerAgentId = null,
                                    authScope = DynamicEventAuthScope(rootAgentId = agent.rootAgentId, agentId = agent.agentId),
                                    body = DynamicEventBody.AskCancelled(
                                        agentId = agent.agentId,
                                        epoch = id.epoch,
                                        askId = id.ask,
                                        reason = canc.reason,
                                        cancelledAt = canc.cancelledAt,
                                    ),
                                )
                                ValidatedEventRegistration.Ready(
                                    EventOutcome.Occurred(
                                        eventId = raw,
                                        occurredAt = canc.cancelledAt,
                                        payloadJson = DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), restored),
                                        ownerAgentId = null,
                                    ),
                                )
                            }
                            else -> throw DynamicEventException(
                                DynamicEventErrorCode.EventExpired,
                                "Ask ${id.ask} was settled in an earlier epoch without retained event proof.",
                            )
                        }
                    }
                }
            }
            is DynamicEventId.Completed -> {
                val agent = liveAgent ?: throw DynamicEventException(DynamicEventErrorCode.NotFound, "Agent ${id.agent} does not exist.")
                // The Agent lock serializes this observation with begin, completion and stop.
                val running = agent.turnClock.value > 0L && !isTurnStopped(agent.agentId, agent.turnClock)
                val current = if (running) null else jdbc.readEffectiveCompletion(agent.agentId)
                if (current == null) ValidatedEventRegistration.Pending(raw) else {
                    val restored = current.waitPayload(agent)
                    ValidatedEventRegistration.Ready(
                        EventOutcome.Occurred(
                            eventId = raw,
                            occurredAt = current.createdAt,
                            payloadJson = DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), restored),
                            ownerAgentId = null,
                        ),
                    )
                }
            }
            is DynamicEventId.Stopped -> {
                val agent = liveAgent ?: throw DynamicEventException(DynamicEventErrorCode.NotFound, "Agent ${id.agent} does not exist.")
                val i = id.turn.value
                val t = agent.turnClock.value
                when {
                    i in 1L until t -> {
                        val restored = DynamicEventRecordPayload(
                            ownerAgentId = null,
                            authScope = DynamicEventAuthScope(rootAgentId = agent.rootAgentId, agentId = agent.agentId),
                            body = DynamicEventBody.AgentStopped(agent.agentId, id.turn),
                        )
                        ValidatedEventRegistration.Ready(
                            EventOutcome.Occurred(
                                eventId = raw,
                                occurredAt = null,
                                payloadJson = DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), restored),
                                ownerAgentId = null,
                            ),
                        )
                    }
                    i > 0L && (i == t || t < Long.MAX_VALUE && i == t + 1L) -> ValidatedEventRegistration.Pending(raw)
                    else -> throw DynamicEventException(
                        DynamicEventErrorCode.UnissuedGeneration,
                        "Stopped generation $i is unissued for agent ${id.agent} (turn_clock=$t).",
                    )
                }
            }
            is DynamicEventId.Fired -> {
                val rootId = lockedSchedules[id.scheduleId]
                    ?: throw DynamicEventException(DynamicEventErrorCode.NotFound, "Schedule ${id.scheduleId} does not exist.")
                val job = readScheduleJobState(jdbc, id.scheduleId)
                    ?: throw DynamicEventException(DynamicEventErrorCode.NotFound, "Schedule ${id.scheduleId} has no active job.")
                when {
                    id.fireSeq < job.fireSeq ->
                        throw DynamicEventException(DynamicEventErrorCode.EventExpired, "Schedule ${id.scheduleId} fire_seq ${id.fireSeq} already expired.")
                    id.fireSeq > job.fireSeq ->
                        throw DynamicEventException(DynamicEventErrorCode.UnissuedGeneration, "Schedule ${id.scheduleId} fire_seq ${id.fireSeq} not yet issued.")
                    job.status == "dead_letter" ->
                        ValidatedEventRegistration.Failed("SCHEDULE_DEAD_LETTERED:${job.lastError ?: "UNKNOWN"}")
                    else -> {
                        val _unused = rootId
                        ValidatedEventRegistration.Pending(raw)
                    }
                }
            }
            is DynamicEventId.Timeout -> error("Unreachable private timeout")
        }
        results += outcome
    }

    return results
}

/**
 * Retires a set of pending dynamic events (e.g. during `delete(root)`, `discardUninitializedChild`,
 * schedule deletion, or expired terminal preparing ticket cleanup) in strict §四.1 lock order:
 * - Pre-reads all affected waits, competing events, and external-tree managed recipient agents.
 * - Level 1: Acquires tree locks strictly ascending (`deletingRootAgentId` Exclusive, [extraTreeLocks],
 *   and all affected external recipient trees Shared).
 * - Level 2: Acquires agent locks strictly ascending (`deletingAgentIds` FOR UPDATE, [extraAgentLocks],
 *   and external-tree managed recipient agents FOR KEY SHARE).
 * - Level 4: Optionally locks [lockScheduleIds] `ORDER BY schedule_id ASC FOR UPDATE`.
 * - Optional [verifyAfterLevel4] callback validates no pre-read state drifted (may throw
 *   [LockOrderDriftException] to retry or return `false` to abort cleanly with zero mutations).
 * - Level 5 & Level 6: Locks `event_awaits` and `dynamic_events`, revalidating membership.
 * - Level 7 & Level 8: Closes deleting-tree waits, resolves surviving waits with `Retired(eventId, reason)`
 *   (or an already-occurred competing fact), cleans Owner interests, and deletes retired unreferenced
 *   Pending shells.
 * - Level 9: Cancels ALL closed `ExpireAwait` jobs together with [extraLevel9JobCancels] in ONE
 *   strictly ascending `(kind COLLATE "C", job_key COLLATE "C")` pass!
 */
public fun JdbcTransaction.retireEventsInStrictOrder(
    schema: String,
    retiringEventIds: Set<String>,
    reason: String,
    now: Instant,
    deletingRootAgentId: AgentId? = null,
    deletingAgentIds: Set<AgentId> = emptySet(),
    extraTreeLocks: Map<AgentId, TreeLockMode> = emptyMap(),
    extraAgentLocks: Map<AgentId, RowLockMode> = emptyMap(),
    lockScheduleIds: Set<Long> = emptySet(),
    extraLevel9JobCancels: Collection<JobRef<*>> = emptyList(),
    allowDeleteTerminalPreparing: Boolean = false,
    verifyAfterLevel4: (JdbcTransaction.(lockedAgents: Map<AgentId, LockedAgentMetadata>, lockedScheduleRoots: Map<Long, AgentId>) -> Boolean)? = null,
    acpControlEncoder: ((EventAwaitRecord, EventOutcome) -> TurnControl)? = ::defaultAcpControlEncoder,
): Boolean {
    val jdbc = connection.connection as Connection

    // Unlocked pre-read: discover all waits touching retiring events OR owned by deleting agents.
    val preWaitIdsFromEvents = findWaitIdsByEventsUnlocked(jdbc, retiringEventIds)
    val preWaitIdsFromDeletingAgents = findWaitIdsByAgentsUnlocked(jdbc, deletingAgentIds)
    val preAllWaitIds = (preWaitIdsFromEvents + preWaitIdsFromDeletingAgents).toSet()
    val preWaitMeta = readWaitAgentsUnlocked(jdbc, preAllWaitIds)

    val externalManagedAgents = preWaitMeta.values.filter { it.mode.isManaged && it.agentId != null && it.agentId !in deletingAgentIds }
        .mapNotNull { it.agentId }
        .toSet()
    val externalRoots = lookupRootAgentIds(externalManagedAgents)

    // Level 1: Trees strictly ascending.
    val treeLocks = LinkedHashMap<AgentId, TreeLockMode>()
    for ((rootId, mode) in extraTreeLocks) mergeTreeLock(treeLocks, rootId, mode)
    if (deletingRootAgentId != null) mergeTreeLock(treeLocks, deletingRootAgentId, TreeLockMode.Exclusive)
    for (rootId in externalRoots.values) mergeTreeLock(treeLocks, rootId, TreeLockMode.Shared)
    acquireSessionTreeLocks(treeLocks)

    // Level 2: Agents strictly ascending.
    val agentLocks = LinkedHashMap<AgentId, RowLockMode>()
    for ((agentId, mode) in extraAgentLocks) mergeRowLock(agentLocks, agentId, mode)
    for (agentId in deletingAgentIds) mergeRowLock(agentLocks, agentId, RowLockMode.Update)
    for (agentId in externalManagedAgents) mergeRowLock(agentLocks, agentId, RowLockMode.KeyShare)
    val lockedAgents = lockAgentsAscending(agentLocks)
    for (agentId in externalManagedAgents) {
        val meta = lockedAgents[agentId]
        if (meta != null && meta.rootAgentId !in treeLocks) {
            throw LockOrderDriftException("External recipient agent $agentId root ${meta.rootAgentId} not pre-locked.")
        }
    }

    // Level 4: Schedules strictly ascending FOR UPDATE (before Level 5-6!).
    val lockedScheduleRoots = lockSchedulesForUpdateAscending(jdbc, lockScheduleIds)

    // Caller verification hook under Level 1..4 locks (before touching Level 5..9).
    if (verifyAfterLevel4 != null && !verifyAfterLevel4(this, lockedAgents, lockedScheduleRoots)) {
        return false
    }

    // Re-read deleting tree waits and event waits under Level 1..4 locks.
    val confirmedDeletingWaits = findWaitIdsByAgentsUnlocked(jdbc, deletingAgentIds)
    val confirmedEventWaits = findWaitIdsByEventsUnlocked(jdbc, retiringEventIds)
    val confirmedAllWaitIds = (confirmedDeletingWaits + confirmedEventWaits).toSet()
    if (!preAllWaitIds.containsAll(confirmedAllWaitIds)) {
        throw LockOrderDriftException("New wait registered on retiring events before lock acquisition.")
    }

    // Level 5: event_awaits ascending.
    val lockedWaits = lockEventAwaitsAscending(confirmedAllWaitIds)
    // Verify all managed recipient agents of surviving waits were locked in Level 2.
    for ((awaitId, w) in lockedWaits) {
        if (w.mode.isManaged && w.agentId != null && w.agentId !in deletingAgentIds && w.agentId !in agentLocks) {
            throw LockOrderDriftException("Surviving managed wait $awaitId recipient ${w.agentId} not pre-locked.")
        }
    }

    // Level 6: dynamic_events ascending COLLATE "C".
    val currentCompetingEvents = findEventsByWaitsUnlocked(jdbc, lockedWaits.keys)
    val neededEvents = (retiringEventIds + currentCompetingEvents + lockedWaits.keys.map { DynamicEventId.Timeout(it).encode() }).toSet()
    val lockedEvents = lockDynamicEventsAscending(neededEvents)

    // Re-verify no new wait joined any retiring event while locking Level 5 -> Level 6.
    val recheckedEventWaits = findWaitIdsByEventsUnlocked(jdbc, retiringEventIds)
    if (!lockedWaits.keys.containsAll(recheckedEventWaits)) {
        throw LockOrderDriftException("Concurrent wait interest added on retiring event before Level 6 lock.")
    }

    val normalizedNow = now.normalizeToPostgresMicros()
    val awaitIdsToCancelExpiry = LinkedHashSet<AwaitId>()

    // 1. Close deleting-tree waits (no outbox needed; defer Level 9 job cancel to unified pass).
    val deletingWaitsToClose = lockedWaits.values.filter { it.agentId != null && it.agentId in deletingAgentIds }.map { it.awaitId }
    if (deletingWaitsToClose.isNotEmpty()) {
        closeWaitsBatchInTx(deletingWaitsToClose, cancelExpiryJob = false)
        awaitIdsToCancelExpiry += deletingWaitsToClose
    }

    // 2. Resolve surviving waits referencing any retiring unoccurred event (defer Level 9 job cancel).
    val unoccurredRetiring = if (allowDeleteTerminalPreparing) {
        retiringEventIds.filter { id ->
            val row = lockedEvents[id]
            row != null && !row.isOccurred && row.deadline != null && row.deadline <= normalizedNow
        }.toSet()
    } else {
        retiringEventIds.filter { id -> lockedEvents[id]?.isOccurred != true }.toSet()
    }
    val survivingWaits = lockedWaits.values
        .filter { it.agentId == null || it.agentId !in deletingAgentIds }
        .sortedBy { it.awaitId.value }

    for (wait in survivingWaits) {
        if (wait.resultJson != null) continue
        val waitTargets = findOrderedWaitTargets(jdbc, wait.awaitId)
        val firstRetiringTarget = waitTargets.firstOrNull { it.first > 0 && it.second in unoccurredRetiring }?.second
            ?: continue
        val res = resolveWaitInTx(
            schema = schema,
            wait = wait,
            lockedEvents = lockedEvents,
            now = normalizedNow,
            retiredEvent = firstRetiringTarget to reason,
            directConsume = false,
            cancelExpiryJob = false,
            acpControlEncoder = acpControlEncoder,
        )
        if (res is WaitResolutionResult.Resolved) {
            awaitIdsToCancelExpiry += wait.awaitId
        }
    }

    // 3. Remove Owner interests on retiring unoccurred events and delete retired Pending shells with 0 refs/outbox.
    if (unoccurredRetiring.isNotEmpty()) {
        val retiringArray = jdbc.createArrayOf("text", unoccurredRetiring.sorted().toTypedArray())
        try {
            jdbc.prepareStatement(
                "DELETE FROM event_interests WHERE event_id = ANY(?) AND owner_agent_id IS NOT NULL",
            ).use { stmt ->
                stmt.setArray(1, retiringArray)
                stmt.executeUpdate()
            }
            val deadlineClause = if (allowDeleteTerminalPreparing) "AND d.deadline IS NOT NULL AND d.deadline <= ?" else "AND d.deadline IS NULL"
            jdbc.prepareStatement(
                """
                DELETE FROM dynamic_events d
                WHERE d.event_id = ANY(?)
                  AND d.occurred_at IS NULL
                  $deadlineClause
                  AND NOT EXISTS (SELECT 1 FROM event_interests i WHERE i.event_id = d.event_id)
                  AND NOT EXISTS (SELECT 1 FROM pg_wakeup_outbox o WHERE o.event_id = d.event_id)
                """.trimIndent(),
            ).use { stmt ->
                stmt.setArray(1, retiringArray)
                if (allowDeleteTerminalPreparing) {
                    stmt.setObject(2, normalizedNow.toJavaInstant().atOffset(ZoneOffset.UTC))
                }
                stmt.executeUpdate()
            }
        } finally {
            retiringArray.free()
        }
    }

    // Level 9: Cancel ALL ExpireAwait + caller-supplied scheduled_jobs in ONE strictly ascending
    // (kind COLLATE "C", job_key COLLATE "C") pass!
    val allJobCancels = buildList<JobRef<*>> {
        for (awaitId in awaitIdsToCancelExpiry) add(ExpireAwaitJob.ref(awaitId.value))
        addAll(extraLevel9JobCancels)
    }.distinctBy { it.definition.kind.value to it.key.value }
        .sortedWith(compareBy<JobRef<*>>({ it.definition.kind.value }, { it.key.value }))

    if (allJobCancels.isNotEmpty()) {
        withJobs {
            for (ref in allJobCancels) {
                cancelIfPresent(ref)
            }
        }
    }
    return true
}

internal fun EventAwaitRecord.deliveryControl(
    outcome: EventOutcome,
    commandId: String,
    acpControlEncoder: ((EventAwaitRecord, EventOutcome) -> TurnControl)?,
): TurnControl = when (mode) {
    EventWaitMode.Builtin -> TurnControl.BuiltinAwaitEvent(
        commandId, checkNotNull(epoch), awaitId, checkNotNull(callId), outcome,
    )
    EventWaitMode.Acp -> {
        val control = (acpControlEncoder ?: ::defaultAcpControlEncoder)(this, outcome)
        if (control.commandId == commandId) control else {
            val codec = TurnControl.serializer()
            val fields = TurnControlJson.encodeToJsonElement(codec, control).jsonObject
            TurnControlJson.decodeFromJsonElement(codec, JsonObject(fields + ("commandId" to JsonPrimitive(commandId))))
                .also { check(it.commandId == commandId) }
        }
    }
    else -> error("External wait $awaitId has no managed delivery")
}

internal fun java.sql.ResultSet.readEventAwaitRecord(): EventAwaitRecord = EventAwaitRecord(
    awaitId = AwaitId(getLong(1)),
    mode = EventWaitMode.fromWireName(getString(2)),
    principal = getString(3),
    hostBindingJson = getString(4),
    agentId = getInt(5).let { if (wasNull()) null else AgentId(it) },
    epoch = getLong(6).let { if (wasNull()) null else RevertClock(it) },
    askId = getLong(7).let { if (wasNull()) null else AskId(it) },
    turnClock = getLong(8).let { if (wasNull()) null else TurnClock(it) },
    leaseId = getString(9),
    promptSeq = getLong(10).let { if (wasNull()) null else it },
    callId = getString(11),
    expiresAt = getObject(12, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
    attachVersion = getLong(13),
    attachSeq = getLong(14),
    attachHandle = getString(15),
    activeUntil = getObject(16, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
    attachedUntil = getObject(17, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
    resultJson = getString(18),
    consumedAt = getObject(19, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
    retainUntil = getObject(20, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
)

private data class WaitAgentHeader(val awaitId: AwaitId, val mode: EventWaitMode, val agentId: AgentId?)
private data class ScheduleJobState(val fireSeq: Long, val status: String, val lastError: String?)

private fun readDynamicEventsUnlocked(jdbc: Connection, eventIds: Collection<String>): Map<String, DynamicEventRow> {
    if (eventIds.isEmpty()) return emptyMap()
    val array = jdbc.createArrayOf("text", eventIds.toSet().toTypedArray())
    return try {
        jdbc.prepareStatement("SELECT event_id, payload_json, occurred_at, deadline FROM dynamic_events WHERE event_id = ANY(?)").use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val row = DynamicEventRow(
                            eventId = rs.getString(1),
                            payloadJson = rs.getString(2),
                            occurredAt = rs.getObject(3, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                            deadline = rs.getObject(4, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                        )
                        put(row.eventId, row)
                    }
                }
            }
        }
    } finally {
        array.free()
    }
}

private fun readScheduleRootsUnlocked(jdbc: Connection, scheduleIds: Collection<Long>): Map<Long, AgentId> {
    if (scheduleIds.isEmpty()) return emptyMap()
    val array = jdbc.createArrayOf("int8", scheduleIds.toSet().toTypedArray())
    return try {
        jdbc.prepareStatement("SELECT schedule_id, root_agent_id FROM schedules WHERE schedule_id = ANY(?)").use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildMap { while (rs.next()) put(rs.getLong(1), AgentId(rs.getInt(2))) }
            }
        }
    } finally {
        array.free()
    }
}

private fun lockSchedulesKeyShareAscending(jdbc: Connection, scheduleIds: Collection<Long>): Map<Long, AgentId> {
    if (scheduleIds.isEmpty()) return emptyMap()
    val array = jdbc.createArrayOf("int8", scheduleIds.toSet().sorted().toTypedArray())
    return try {
        jdbc.prepareStatement(
            "SELECT schedule_id, root_agent_id FROM schedules WHERE schedule_id = ANY(?) ORDER BY schedule_id ASC FOR KEY SHARE",
        ).use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildMap { while (rs.next()) put(rs.getLong(1), AgentId(rs.getInt(2))) }
            }
        }
    } finally {
        array.free()
    }
}

private fun lockSchedulesForUpdateAscending(jdbc: Connection, scheduleIds: Collection<Long>): Map<Long, AgentId> {
    if (scheduleIds.isEmpty()) return emptyMap()
    val array = jdbc.createArrayOf("int8", scheduleIds.toSet().sorted().toTypedArray())
    return try {
        jdbc.prepareStatement(
            "SELECT schedule_id, root_agent_id FROM schedules WHERE schedule_id = ANY(?) ORDER BY schedule_id ASC FOR UPDATE",
        ).use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildMap { while (rs.next()) put(rs.getLong(1), AgentId(rs.getInt(2))) }
            }
        }
    } finally {
        array.free()
    }
}

private fun readScheduleJobState(jdbc: Connection, scheduleId: Long): ScheduleJobState? =
    jdbc.prepareStatement(
        "SELECT fire_seq, status, last_error FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = ?",
    ).use { stmt ->
        stmt.setString(1, scheduleId.toString())
        stmt.executeQuery().use { rs ->
            if (!rs.next()) null else ScheduleJobState(rs.getLong(1), rs.getString(2), rs.getString(3))
        }
    }

internal fun findWaitIdsByEventsUnlocked(jdbc: Connection, eventIds: Collection<String>): List<AwaitId> {
    if (eventIds.isEmpty()) return emptyList()
    val array = jdbc.createArrayOf("text", eventIds.toSet().toTypedArray())
    return try {
        jdbc.prepareStatement(
            "SELECT DISTINCT await_id FROM event_interests WHERE event_id = ANY(?) AND await_id IS NOT NULL",
        ).use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(AwaitId(rs.getLong(1))) } }
        }
    } finally {
        array.free()
    }
}

internal fun findWaitIdsByAgentsUnlocked(jdbc: Connection, agentIds: Collection<AgentId>): List<AwaitId> {
    if (agentIds.isEmpty()) return emptyList()
    val array = jdbc.createArrayOf("int4", agentIds.mapTo(LinkedHashSet()) { it.value }.toTypedArray())
    return try {
        jdbc.prepareStatement("SELECT await_id FROM event_awaits WHERE agent_id = ANY(?)").use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(AwaitId(rs.getLong(1))) } }
        }
    } finally {
        array.free()
    }
}

private fun readWaitAgentsUnlocked(jdbc: Connection, awaitIds: Collection<AwaitId>): Map<AwaitId, WaitAgentHeader> {
    if (awaitIds.isEmpty()) return emptyMap()
    val array = jdbc.createArrayOf("int8", awaitIds.mapTo(LinkedHashSet()) { it.value }.toTypedArray())
    return try {
        jdbc.prepareStatement("SELECT await_id, mode, agent_id FROM event_awaits WHERE await_id = ANY(?)").use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val id = AwaitId(rs.getLong(1))
                        val mode = EventWaitMode.fromWireName(rs.getString(2))
                        val agent = rs.getInt(3).let { if (rs.wasNull()) null else AgentId(it) }
                        put(id, WaitAgentHeader(id, mode, agent))
                    }
                }
            }
        }
    } finally {
        array.free()
    }
}

internal fun findEventsByWaitsUnlocked(jdbc: Connection, awaitIds: Collection<AwaitId>): Set<String> {
    if (awaitIds.isEmpty()) return emptySet()
    val array = jdbc.createArrayOf("int8", awaitIds.mapTo(LinkedHashSet()) { it.value }.toTypedArray())
    return try {
        jdbc.prepareStatement("SELECT DISTINCT event_id FROM event_interests WHERE await_id = ANY(?)").use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildSet { while (rs.next()) add(rs.getString(1)) }
            }
        }
    } finally {
        array.free()
    }
}

internal fun findOrderedWaitTargets(jdbc: Connection, awaitId: AwaitId): List<Pair<Int, String>> =
    jdbc.prepareStatement("SELECT position, event_id FROM event_interests WHERE await_id = ? ORDER BY position ASC").use { stmt ->
        stmt.setLong(1, awaitId.value)
        stmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.getInt(1) to rs.getString(2)) }
        }
    }
