package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.scheduler.contract.Guard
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
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

// A stable completion address only holds subscriptions. Even a legacy Occurred row at
// that address is not a result: only the rebound completion-commit fact can win a wait.
private val DynamicEventRow.isWaitOccurrence: Boolean
    get() = isOccurred && parseDynamicEventIdOrNull(eventId) !is DynamicEventId.Completed

public const val WaitColumns: String = "await_id, mode, principal, host_binding::text, agent_id, epoch, ask_id, turn_clock, lease_id, prompt_seq, call_id, expires_at, attach_version, attach_seq, attach_handle, active_until, attached_until, result_json, consumed_at, retain_until"

/** Allocates an address in the creator's namespace, independently of the recipient of exit notifications. */
public fun JdbcTransaction.allocateTerminalRef(agents: AgentTxLockPort, schema: String, creator: AgentId? = null): EnvironmentTerminalRef {
    if (creator == null) return EnvironmentTerminalRef.forCli(nextNonCyclicSequence(schema, "terminal_ref_seq"))
    return EnvironmentTerminalRef.forAgent(creator.value, agents.allocateTerminalSequence(this, creator))
}

/** Allocates a Home-monotonic positive [AwaitId] from `<schema>.event_await_id_seq` (NO CYCLE). */
public fun JdbcTransaction.allocateAwaitId(schema: String): AwaitId =
    AwaitId(nextNonCyclicSequence(schema, "event_await_id_seq"))

private fun JdbcTransaction.nextNonCyclicSequence(schema: String, sequenceName: String): Long {
    val jdbc = waitConnection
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
    val jdbc = waitConnection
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

public suspend fun EventDatabase.readDynamicTerminalState(ref: EnvironmentTerminalRef): DynamicTerminalEventState? =
    suspendTransaction {
        val key = DynamicEventId.Exited(ref).encode()
        val row = readDynamicEvents(connection.connection as Connection, listOf(key))[key]
            ?: return@suspendTransaction null
        when {
            row.isOccurred -> DynamicTerminalEventState.Occurred(row.payloadJson, row.occurredAt)
            row.payloadJson == null -> DynamicTerminalEventState.Retired("Missing dispatch ticket")
            row.isTerminalPreparing -> DynamicTerminalEventState.Preparing(
                DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), checkNotNull(row.payloadJson)), row.deadline,
            )
            else -> DynamicTerminalEventState.Running(
                DynamicEventJson.decodeFromString(TerminalRunningPayload.serializer(), checkNotNull(row.payloadJson)),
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
    database: EventDatabase,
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
    val jdbc = waitConnection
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
    val jdbc = waitConnection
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
    return readDynamicEvents(waitConnection, eventIds, lock = true)
}

/** Locks the requested `event_awaits` rows strictly in ascending `await_id` order (Level 5). */
public fun JdbcTransaction.lockEventAwaitsAscending(awaitIds: Collection<AwaitId>): Map<AwaitId, EventAwaitRecord> {
    if (awaitIds.isEmpty()) return emptyMap()
    val sorted = awaitIds.mapTo(LinkedHashSet()) { it.value }.sorted()
    val jdbc = waitConnection
    return jdbc.withArray("int8", sorted.toTypedArray()) { array ->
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
    }
}

/** Caller holds emitter and same-tree owner locks. Acquire levels 6–8 only:
 * event, owner interests, outbox. Cross-tree receivers and waits are handled separately. */
public fun JdbcTransaction.emitDynamicEventInTx(
    agents: AgentTxLockPort,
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
    val jdbc = waitConnection
    if (allowInsertOnEmit) {
        ensurePendingDynamicEventInTx(eventId)
    }
    val row = lockDynamicEventsAscending(listOf(eventId))[eventId]
        ?: return EmitDynamicEventResult.RetiredOrMissing
    val pendingPayload = row.payloadJson
    if (row.isOccurred) {
        return EmitDynamicEventResult.AlreadyOccurred(row)
    }
    if (row.isTerminalPending && pendingPayload != null) {
        val preparing = DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), pendingPayload)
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
            else -> agents.currentEpoch(this, matchingOwner.first)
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
    val jdbc = waitConnection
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

/** Remove both delivery generations only after durable consumption or termination. */
public fun JdbcTransaction.cleanupWaitOutboxObligationsInTx(agentId: AgentId, awaitId: AwaitId) {
    cleanupWaitOutboxObligationsInTx(agentId, listOf(awaitId))
}

public fun JdbcTransaction.cleanupWaitOutboxObligationsInTx(agentId: AgentId, awaitIds: Collection<AwaitId>) {
    if (awaitIds.isEmpty()) return
    val jdbc = waitConnection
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

/** Caller holds waits and competing events (including private timeouts). Remove interests and
 * unreferenced pending shells before cancelling jobs in key order. An expiry job never cancels itself. */
public fun JdbcTransaction.closeWaitsBatchInTx(
    awaitIds: Collection<AwaitId>,
    cancelExpiryJob: Boolean = true,
    retiredPlainPendingEventIds: Set<String> = emptySet(),
) {
    if (awaitIds.isEmpty()) return
    val distinctAwaitIds = awaitIds.toSet().sortedBy { it.value }
    val jdbc = waitConnection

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

public fun JdbcTransaction.cancelWaitExpiryJobs(ids: Collection<AwaitId>) {
    val sortedRefs = ids.map { ExpireAwaitJob.ref(it.value) }
        .sortedBy { it.key.value }
    withJobs {
        for (ref in sortedRefs) {
            cancelIfPresent(ref)
        }
    }
}

/** Requires the receiver tree, agent, wait and all competing events locked in order.
 * A real fact takes precedence over retirement, delivery failure and timeout. */
public fun JdbcTransaction.resolveWaitInTx(
    agents: AgentTxLockPort,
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
    acpControlEncoder: AcpControlEncoder? = ::defaultAcpControlEncoder,
    eventRetention: Duration = DefaultOccurredEventRetention,
    awaitRetention: Duration = DefaultAwaitResultRetention,
): WaitResolutionResult {
    wait.decodedOutcomeOrNull()?.let { existing ->
        return WaitResolutionResult.AlreadyResolved(existing)
    }

    val jdbc = waitConnection
    val interests = findOrderedWaitTargets(jdbc, wait.awaitId)

    // Real facts (position > 0) ALWAYS win over timeout/retirement/delivery_failed if already occurred.
    var winner: EventOutcome? = null
    for ((position, eventId) in interests) {
        if (position <= 0) continue
        // Completion may have rebound the interest between target discovery and
        // acquiring its stable-address lock. The newly visible occurrence is
        // immutable and cannot be collected while this interest still references it.
        val ev = lockedEvents[eventId] ?: if (eventId.startsWith("completion-commit:")) {
            readDynamicEvents(jdbc, listOf(eventId))[eventId]
        } else null
        if (ev == null) continue
        val payload = ev.payloadJson ?: continue
        if (ev.isWaitOccurrence && ev.occurredAt != null) {
            val decoded = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), payload)
            val body = decoded.body
            winner = EventOutcome.Occurred(
                eventId = if (ev.eventId.startsWith("completion-commit:") && body is DynamicEventBody.SubagentCompleted) {
                    DynamicEventId.Completed(body.childAgentId).encode()
                } else ev.eventId,
                occurredAt = ev.occurredAt,
                payloadJson = payload,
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
            (wait.expiresAt?.let { resolvedAt >= it } == true)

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
                            agents = agents,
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

/** Register under the receiving tree and agent locks. An immediate winner needs an outbox
 * entry but no timeout shell or expiry job. */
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
    val jdbc = waitConnection

    // Lock target dynamic_events in Level 6 ascending C order before inspecting.
    val lockedTargets = if (validatedTargets == null) lockDynamicEventsAscending(targetEventIds) else emptyMap()
    var immediateWinner = validatedTargets?.firstReadyOrNull()
    for (eventId in if (validatedTargets == null) targetEventIds else emptyList()) {
        val row = lockedTargets[eventId]
        if (row != null && row.isWaitOccurrence && row.payloadJson != null && row.occurredAt != null) {
            val decoded = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), checkNotNull(row.payloadJson))
            immediateWinner = EventOutcome.Occurred(
                eventId = row.eventId,
                occurredAt = row.occurredAt,
                payloadJson = checkNotNull(row.payloadJson),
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
    val jdbc = waitConnection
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

internal fun List<ValidatedEventRegistration>.firstReadyOrNull(): EventOutcome.Occurred? =
    firstNotNullOfOrNull { (it as? ValidatedEventRegistration.Ready)?.outcome }

/** A validated target is either a retained/restored occurrence or a live subscription. */
public sealed interface ValidatedEventRegistration {
    public data class Ready(public val outcome: EventOutcome.Occurred) : ValidatedEventRegistration
    public data class Pending(public val eventId: String) : ValidatedEventRegistration
}

public fun JdbcTransaction.validateAndLockDynamicEventTargetsInTx(
    agents: AgentTxLockPort,
    rawEventIds: List<String>,
    authorizer: DynamicEventAuthorizer,
    extraTreeLocks: Map<AgentId, TreeLockMode> = emptyMap(),
    extraAgentLocks: Map<AgentId, RowLockMode> = emptyMap(),
): Pair<Map<String, DynamicEventRow>, List<ValidatedEventRegistration>> {
    val parsed = parseWaitTargets(rawEventIds)
    val locks = lockWaitTargets(agents, parsed, extraTreeLocks, extraAgentLocks)
    return locks.events to validateWaitTargets(agents, parsed, authorizer, locks)
}

public fun parseWaitTargets(rawEventIds: List<String>): List<Pair<String, DynamicEventId>> {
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

public class WaitTargetLocks(
    public val agents: Map<AgentId, LockedAgentMetadata>,
    public val events: Map<String, DynamicEventRow>,
)

public fun JdbcTransaction.lockWaitTargets(
    agents: AgentTxLockPort,
    parsed: List<Pair<String, DynamicEventId>>,
    extraTreeLocks: Map<AgentId, TreeLockMode>,
    extraAgentLocks: Map<AgentId, RowLockMode>,
    lockPriorWaits: (JdbcTransaction.() -> Collection<String>)? = null,
): WaitTargetLocks {
    val jdbc = waitConnection
    // Unlocked pre-read of referenced entities and retained dynamic_events to plan Level 1-6 locks.
    val preReadEvents = readDynamicEvents(jdbc, parsed.map { it.first })
    val referencedAgents = LinkedHashSet<AgentId>()
    for ((raw, id) in parsed) {
        when (id) {
            is DynamicEventId.Resolved -> referencedAgents += id.agent
            is DynamicEventId.Completed -> referencedAgents += id.agent
            is DynamicEventId.Stopped -> referencedAgents += id.agent
            is DynamicEventId.Exited -> {
                val ev = preReadEvents[raw]
                if (ev != null && ev.isTerminalPending && ev.payloadJson != null) {
                    val prep = DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), checkNotNull(ev.payloadJson))
                    prep.ownerAgentId?.let { referencedAgents += it }
                }
            }
            is DynamicEventId.Timeout -> Unit
        }
    }

    val agentRoots = agents.lookupRootAgentIds(this, referencedAgents)

    val treeLocks = LinkedHashMap<AgentId, TreeLockMode>(extraTreeLocks)
    for (rootId in agentRoots.values) mergeTreeLock(treeLocks, rootId, TreeLockMode.Shared)

    // Level 1: Trees ascending.
    agents.acquireSessionTreeLocks(this, treeLocks)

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
    val lockedAgents = agents.lockAgentsAscending(this, agentLocks)
    for ((agentId, meta) in lockedAgents) {
        if (meta.rootAgentId !in treeLocks) {
            throw LockOrderDriftException("Agent $agentId root ${meta.rootAgentId} was not pre-locked.")
        }
    }

    // Existing waits precede all competing events, including those of the replacement snapshot.
    val priorTargets = lockPriorWaits?.invoke(this).orEmpty()
    val lockedEvents = lockDynamicEventsAscending(parsed.map { it.first } + priorTargets)
    return WaitTargetLocks(lockedAgents, lockedEvents)
}

public fun JdbcTransaction.validateWaitTargets(
    agents: AgentTxLockPort,
    parsed: List<Pair<String, DynamicEventId>>,
    authorizer: DynamicEventAuthorizer,
    locks: WaitTargetLocks,
): List<ValidatedEventRegistration> {
    val lockedAgents = locks.agents
    val lockedEvents = locks.events

    val results = ArrayList<ValidatedEventRegistration>(parsed.size)
    for ((raw, id) in parsed) {
        val row = lockedEvents[raw]
        // Row 1: exact retained Occurred fact wins (even after entity deletion), verified against frozen authScope.
        if (row != null && row.isWaitOccurrence && row.payloadJson != null && row.occurredAt != null) {
            val decoded = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), checkNotNull(row.payloadJson))
            if (!authorizer.isAuthorized(id, decoded.authScope, decoded.authScope.rootAgentId, decoded.authScope.agentId)) {
                throw DynamicEventException(DynamicEventErrorCode.Forbidden, "Not authorized to observe '$raw'.")
            }
            results += ValidatedEventRegistration.Ready(
                EventOutcome.Occurred(raw, row.occurredAt, checkNotNull(row.payloadJson), decoded.ownerAgentId),
            )
            continue
        }

        // Check authorization against live entity before disclosing existence / generation errors where applicable.
        val liveAgent = when (id) {
            is DynamicEventId.Resolved -> lockedAgents[id.agent]
            is DynamicEventId.Completed -> lockedAgents[id.agent]
            is DynamicEventId.Stopped -> lockedAgents[id.agent]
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
                        val entries = agents.latestAsks(this, agent.agentId)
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
                val current = if (running) null else agents.completion(this, agent)
                if (current == null) ValidatedEventRegistration.Pending(raw) else {
                    val (createdAt, restored) = current
                    ValidatedEventRegistration.Ready(
                        EventOutcome.Occurred(
                            eventId = raw,
                            occurredAt = createdAt,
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
            is DynamicEventId.Timeout -> error("Unreachable private timeout")
        }
        results += outcome
    }

    return results
}

/** Pre-read participants, then lock trees → agents → waits → events → interests → outbox → jobs.
 * Recheck membership before mutation; drift retries the entire transaction. Deleting agents lose
 * their waits; survivors receive the first winning fact or a retirement outcome. */
public fun JdbcTransaction.retireEventsInStrictOrder(
    agents: AgentTxLockPort,
    schema: String,
    retiringEventIds: Set<String>,
    reason: String,
    now: Instant,
    deletingRootAgentId: AgentId? = null,
    deletingAgentIds: Set<AgentId> = emptySet(),
    extraTreeLocks: Map<AgentId, TreeLockMode> = emptyMap(),
    allowDeleteTerminalPreparing: Boolean = false,
    verifyAfterAgentLocks: (JdbcTransaction.(lockedAgents: Map<AgentId, LockedAgentMetadata>) -> Boolean)? = null,
    acpControlEncoder: AcpControlEncoder? = ::defaultAcpControlEncoder,
): Boolean {
    val jdbc = waitConnection

    // Unlocked pre-read: discover all waits touching retiring events OR owned by deleting agents.
    val preWaitIdsFromEvents = findWaitIdsByEventsUnlocked(jdbc, retiringEventIds)
    val preWaitIdsFromDeletingAgents = findWaitIdsByAgentsUnlocked(jdbc, deletingAgentIds)
    val preAllWaitIds = (preWaitIdsFromEvents + preWaitIdsFromDeletingAgents).toSet()
    val preWaitMeta = readWaitAgentsUnlocked(jdbc, preAllWaitIds)

    val externalManagedAgents = preWaitMeta.values.filter { it.mode.isManaged && it.agentId != null && it.agentId !in deletingAgentIds }
        .mapNotNull { it.agentId }
        .toSet()
    val externalRoots = agents.lookupRootAgentIds(this, externalManagedAgents)

    // Level 1: Trees strictly ascending.
    val treeLocks = LinkedHashMap<AgentId, TreeLockMode>()
    for ((rootId, mode) in extraTreeLocks) mergeTreeLock(treeLocks, rootId, mode)
    if (deletingRootAgentId != null) mergeTreeLock(treeLocks, deletingRootAgentId, TreeLockMode.Exclusive)
    for (rootId in externalRoots.values) mergeTreeLock(treeLocks, rootId, TreeLockMode.Shared)
    agents.acquireSessionTreeLocks(this, treeLocks)

    // Level 2: Agents strictly ascending.
    val agentLocks = LinkedHashMap<AgentId, RowLockMode>()
    for (agentId in deletingAgentIds) mergeRowLock(agentLocks, agentId, RowLockMode.Update)
    for (agentId in externalManagedAgents) mergeRowLock(agentLocks, agentId, RowLockMode.KeyShare)
    val lockedAgents = agents.lockAgentsAscending(this, agentLocks)
    for (agentId in externalManagedAgents) {
        val meta = lockedAgents[agentId]
        if (meta != null && meta.rootAgentId !in treeLocks) {
            throw LockOrderDriftException("External recipient agent $agentId root ${meta.rootAgentId} not pre-locked.")
        }
    }

    if (verifyAfterAgentLocks != null && !verifyAfterAgentLocks(this, lockedAgents)) {
        return false
    }

    // Re-read deleting tree waits and event waits under the tree and agent locks.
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
        val recipient = w.agentId ?: continue
        if (w.mode.isManaged && recipient !in deletingAgentIds && recipient !in agentLocks) {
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
    val (deleting, surviving) = lockedWaits.values.partition { it.agentId?.let(deletingAgentIds::contains) == true }
    val deletingWaitsToClose = deleting.map { it.awaitId }
    if (deletingWaitsToClose.isNotEmpty()) {
        closeWaitsBatchInTx(deletingWaitsToClose, cancelExpiryJob = false)
        awaitIdsToCancelExpiry += deletingWaitsToClose
    }

    // 2. Resolve surviving waits referencing any retiring unoccurred event (defer Level 9 job cancel).
    val unoccurredRetiring = if (allowDeleteTerminalPreparing) {
        retiringEventIds.filter { id ->
            val row = lockedEvents[id]
            row != null && !row.isOccurred && row.deadline?.let { it <= normalizedNow } == true
        }.toSet()
    } else {
        retiringEventIds.filter { id -> lockedEvents[id]?.isOccurred != true }.toSet()
    }
    for (wait in surviving.sortedBy { it.awaitId.value }) {
        if (wait.resultJson != null) continue
        val waitTargets = findOrderedWaitTargets(jdbc, wait.awaitId)
        val firstRetiringTarget = waitTargets.firstOrNull { it.first > 0 && it.second in unoccurredRetiring }?.second
            ?: continue
        val res = resolveWaitInTx(
            agents = agents,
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

    if (awaitIdsToCancelExpiry.isNotEmpty()) cancelWaitExpiryJobs(awaitIdsToCancelExpiry)
    return true
}

internal fun EventAwaitRecord.deliveryControl(
    outcome: EventOutcome,
    commandId: String,
    acpControlEncoder: AcpControlEncoder?,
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

public fun java.sql.ResultSet.readEventAwaitRecord(): EventAwaitRecord = EventAwaitRecord(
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

private fun readDynamicEvents(jdbc: Connection, eventIds: Collection<String>, lock: Boolean = false): Map<String, DynamicEventRow> {
    if (eventIds.isEmpty()) return emptyMap()
    val unique = eventIds.toSet()
    val keys = if (lock) unique.sorted() else unique
    return jdbc.withArray("text", keys.toTypedArray()) { array ->
        val order = if (lock) " ORDER BY event_id COLLATE \"C\" ASC FOR UPDATE" else ""
        jdbc.prepareStatement("SELECT event_id, payload_json, occurred_at, deadline FROM dynamic_events WHERE event_id = ANY(?)$order").use { stmt ->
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
    }
}

internal fun findWaitIdsByEventsUnlocked(jdbc: Connection, eventIds: Collection<String>): List<AwaitId> {
    if (eventIds.isEmpty()) return emptyList()
    return jdbc.withArray("text", eventIds.toSet().toTypedArray()) { array ->
        jdbc.prepareStatement(
            "SELECT DISTINCT await_id FROM event_interests WHERE event_id = ANY(?) AND await_id IS NOT NULL",
        ).use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(AwaitId(rs.getLong(1))) } }
        }
    }
}

internal fun findWaitIdsByAgentsUnlocked(jdbc: Connection, agentIds: Collection<AgentId>): List<AwaitId> {
    if (agentIds.isEmpty()) return emptyList()
    return jdbc.withArray("int4", agentIds.mapTo(LinkedHashSet()) { it.value }.toTypedArray()) { array ->
        jdbc.prepareStatement("SELECT await_id FROM event_awaits WHERE agent_id = ANY(?)").use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(AwaitId(rs.getLong(1))) } }
        }
    }
}

private fun readWaitAgentsUnlocked(jdbc: Connection, awaitIds: Collection<AwaitId>): Map<AwaitId, WaitAgentHeader> {
    if (awaitIds.isEmpty()) return emptyMap()
    return jdbc.withArray("int8", awaitIds.mapTo(LinkedHashSet()) { it.value }.toTypedArray()) { array ->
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
    }
}

public fun findEventsByWaitsUnlocked(jdbc: Connection, awaitIds: Collection<AwaitId>): Set<String> {
    if (awaitIds.isEmpty()) return emptySet()
    return jdbc.withArray("int8", awaitIds.mapTo(LinkedHashSet()) { it.value }.toTypedArray()) { array ->
        jdbc.prepareStatement("SELECT DISTINCT event_id FROM event_interests WHERE await_id = ANY(?)").use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildSet { while (rs.next()) add(rs.getString(1)) }
            }
        }
    }
}

internal fun findOrderedWaitTargets(jdbc: Connection, awaitId: AwaitId): List<Pair<Int, String>> =
    jdbc.prepareStatement("SELECT position, event_id FROM event_interests WHERE await_id = ? ORDER BY position ASC").use { stmt ->
        stmt.setLong(1, awaitId.value)
        stmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.getInt(1) to rs.getString(2)) }
        }
    }

public fun JdbcTransaction.isTurnStopped(agentId: AgentId, turnClock: TurnClock): Boolean =
    waitConnection.prepareStatement(
        "SELECT 1 FROM dynamic_events WHERE event_id = ? AND occurred_at IS NOT NULL",
    ).use { stmt ->
        stmt.setString(1, DynamicEventId.Stopped(agentId, turnClock).encode())
        stmt.executeQuery().use { it.next() }
    }

private inline fun <T> Connection.withArray(type: String, values: Array<out Any>, block: (java.sql.Array) -> T): T {
    val array = createArrayOf(type, values)
    return try { block(array) } finally { array.free() }
}
