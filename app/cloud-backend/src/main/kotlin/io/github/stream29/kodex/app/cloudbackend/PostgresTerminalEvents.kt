@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentTransactions
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeLocks
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.normalizeJobInstant
import io.github.stream29.kodex.scheduler.postgres.withJobs
import io.github.stream29.kodex.terminal.*
import io.github.stream29.kodex.tool.intentname.isValidIntentName
import java.sql.Connection
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val TerminalPrepareWindow = 60.seconds

internal class PostgresTerminalEvents(
    private val database: PostgresDatabase,
    private val wakeups: Flow<Unit>?,
) : TerminalEventPort {
    override suspend fun prepare(
        environmentId: EnvironmentId,
        owner: AgentId?,
        notifyOnExit: Boolean,
        ticket: String,
    ): PreparedTerminalSpawn =
        database.suspendTransactionRetryingDrift {
            val lockedOwner = owner?.let { lockSingleAgentInTree(it, RowLockMode.NoKeyUpdate) }
            val pgOwner = lockedOwner?.agentId?.takeIf { notifyOnExit }
            val pgRoot = lockedOwner?.rootAgentId
            val allocatedRef = allocateTerminalRef(database.agentLocks, database.config.schema, creator = lockedOwner?.agentId)
            val prepareDeadline = pgClockTimestamp() + TerminalPrepareWindow
            insertTerminalPreparingEventInTx(
                ref = allocatedRef,
                payload = TerminalPreparingPayload(
                    dispatchTicket = ticket,
                    environmentId = environmentId.value,
                    ownerAgentId = pgOwner,
                    rootAgentId = pgRoot,
                    notifyOnExit = notifyOnExit,
                ),
                deadline = prepareDeadline,
            )
            if (pgOwner != null) {
                registerOwnerInterestInTx(DynamicEventId.Exited(allocatedRef).encode(), pgOwner, ownerEpoch = null)
            }
            PreparedTerminalSpawn(allocatedRef, pgRoot, prepareDeadline.toEpochMilliseconds())
        }

    override suspend fun confirm(ref: EnvironmentTerminalRef, ticket: String): Boolean =
        confirmTerminalStartedInPg(database, ref, ticket)

    override suspend fun retire(ref: EnvironmentTerminalRef, ticket: String, reason: String): Boolean =
        retireTerminalPreparingInPg(database, ref, ticket, reason)

    override suspend fun awaitExit(ref: EnvironmentTerminalRef, timeoutSeconds: Long): TerminalLifecycle =
        database.awaitTerminalExit(ref, timeoutSeconds, wakeups)

    override suspend fun publish(event: TerminalOutboxEvent): Boolean {
        val eventId = DynamicEventId.Exited(event.ref).encode()
        val safeName = event.name.takeIf(String::isValidIntentName)
            ?: event.command.takeIf(String::isValidIntentName)
            ?: "Terminal command"
        val emitResult = database.suspendTransactionRetryingDrift {
            val candidateOwner = event.ownerAgentId?.let(::AgentId)
            val preRootId = candidateOwner?.let { lookupRootAgentId(it) }
            if (preRootId != null) {
                acquireSessionTreeLocks(mapOf(preRootId to TreeLockMode.Shared))
            }
            val lockedOwner = if (candidateOwner != null && preRootId != null) {
                lockAgentsAscending(mapOf(candidateOwner to RowLockMode.KeyShare))[candidateOwner]?.also {
                    if (it.rootAgentId != preRootId) {
                        throw LockOrderDriftException(
                            "Terminal ${event.ref.value} owner $candidateOwner root drifted from $preRootId to ${it.rootAgentId}.",
                        )
                    }
                }
            } else {
                null
            }
            val effectiveOwner = lockedOwner?.agentId?.takeIf { event.notifyOnExit }
            val authRootId = lockedOwner?.rootAgentId ?: event.rootAgentId?.let(::AgentId)
            val pgNow = pgClockTimestamp()
            emitDynamicEventInTx(
                agents = PostgresAgentTransactions,
                schema = database.config.schema,
                eventId = eventId,
                payload = DynamicEventRecordPayload(
                    ownerAgentId = effectiveOwner,
                    authScope = DynamicEventAuthScope(
                        rootAgentId = authRootId,
                        agentId = candidateOwner,
                        parentAgentId = lockedOwner?.parentAgentId,
                        environmentId = event.environmentId.takeIf(String::isNotBlank),
                    ),
                    body = DynamicEventBody.TerminalExited(
                        terminalId = event.ref,
                        name = safeName,
                        command = event.command,
                        status = event.status,
                        exitCode = event.exitCode,
                    ),
                ),
                now = pgNow,
                allowInsertOnEmit = false,
                expectedDispatchTicket = event.dispatchTicket,
                epochlessOwnerSteer = true,
            )
        }
        return when (emitResult) {
            is EmitDynamicEventResult.Transitioned,
            is EmitDynamicEventResult.AlreadyOccurred,
            EmitDynamicEventResult.RetiredOrMissing,
            -> true
            is EmitDynamicEventResult.TicketMismatch -> false
        }
    }
}

/** The request owns this external W. If it disconnects, await.expire still closes W and releases its interests. */
internal suspend fun PostgresDatabase.awaitTerminalExit(
    ref: EnvironmentTerminalRef,
    timeoutSeconds: Long,
    wakeups: Flow<Unit>? = null,
): TerminalLifecycle {
    require(timeoutSeconds > 0)
    val schema = config.schema
    val exitId = DynamicEventId.Exited(ref).encode()
    val awaitId = suspendTransactionRetryingDrift {
        val id = allocateAwaitId(schema)
        val pgNow = pgClockTimestamp()
        val deadline = normalizeJobInstant(pgNow + timeoutSeconds.seconds)
        val attachedUntil = normalizeJobInstant(deadline + 300.seconds)
        val timeoutId = DynamicEventId.Timeout(id).encode()
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            INSERT INTO event_awaits (
                await_id, mode, principal, expires_at,
                attach_seq, attach_claimed, attach_handle, active_until, attached_until
            ) VALUES (?, 'external', ?, ?, 1, TRUE, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, id.value)
            stmt.setString(2, "terminal-spawn:${ref.value}")
            stmt.setObject(3, deadline.toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.setString(4, "terminal-spawn:${ref.value}:${id.value}")
            stmt.setObject(5, deadline.toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.setObject(6, attachedUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.executeUpdate()
        }
        if (exitId !in lockDynamicEventsAscending(listOf(exitId))) {
            rejectBusiness(UNAVAILABLE, "Terminal ${ref.value} has no exit ledger entry.")
        }
        ensurePendingDynamicEventInTx(timeoutId)
        jdbc.prepareStatement(
            "INSERT INTO event_interests (event_id, await_id, position) VALUES (?, ?, 0), (?, ?, 1)",
        ).use { stmt ->
            stmt.setString(1, timeoutId)
            stmt.setLong(2, id.value)
            stmt.setString(3, exitId)
            stmt.setLong(4, id.value)
            stmt.executeUpdate()
        }
        withJobs { upsert(ExpireAwaitJob, id.value, ScheduleSpec.OneShot(deadline), Guard.Missing) }
        id
    }
    val targets = listOf(exitId, DynamicEventId.Timeout(awaitId).encode())
    try {
        while (true) {
            val outcome = suspendTransactionRetryingDrift {
                val wait = lockEventAwaitsAscending(listOf(awaitId))[awaitId]
                    ?: rejectBusiness(UNAVAILABLE, "Terminal wait ${awaitId.value} expired.")
                wait.decodedOutcomeOrNull() ?: when (
                    val result = resolveWaitInTx(PostgresAgentTransactions, schema, wait, lockDynamicEventsAscending(targets), pgClockTimestamp())
                ) {
                    is WaitResolutionResult.Resolved -> result.outcome
                    is WaitResolutionResult.AlreadyResolved -> result.outcome
                    WaitResolutionResult.StillPending -> null
                }
            }
            when (outcome) {
                is EventOutcome.Occurred -> {
                    check(outcome.eventId == exitId)
                    val exit = terminalExitBody(ref, outcome.payloadJson)
                    return when (exit.status) {
                        StableTerminalExitedEvent.Status.Exited -> TerminalLifecycle.Exited(checkNotNull(exit.exitCode))
                        StableTerminalExitedEvent.Status.Killed -> TerminalLifecycle.Killed
                        StableTerminalExitedEvent.Status.Disconnected ->
                            rejectBusiness(UNAVAILABLE, "Terminal ${ref.value} disconnected; exit status is unknown.")
                    }
                }
                is EventOutcome.TimedOut -> return TerminalLifecycle.Running
                is EventOutcome.Retired -> rejectBusiness(UNAVAILABLE, outcome.reason)
                is EventOutcome.DeliveryFailed -> rejectBusiness(UNAVAILABLE, outcome.reason)
                null -> {
                    // This timer only repairs missed notifications. PostgreSQL alone decides timeout vs exit.
                    if (wakeups == null) delay(1.seconds) else withTimeoutOrNull(1.seconds) { wakeups.first() }
                }
            }
        }
    } finally {
        withContext(NonCancellable) {
            runCatching {
                suspendTransactionRetryingDrift {
                    val jdbc = connection.connection as Connection
                    jdbc.prepareStatement(
                        """
                        UPDATE event_awaits
                        SET attach_claimed = FALSE, attach_handle = NULL, active_until = NULL
                        WHERE await_id = ?
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setLong(1, awaitId.value)
                        stmt.executeUpdate()
                    }
                }
            }
        }
    }
}

internal suspend fun confirmTerminalStartedInPg(
    database: PostgresDatabase,
    ref: EnvironmentTerminalRef,
    dispatchTicket: String,
): Boolean = database.suspendTransactionRetryingDrift { confirmTerminalStartedInTx(ref, dispatchTicket) }

internal fun terminalExitBody(ref: EnvironmentTerminalRef, payload: String): DynamicEventBody.TerminalExited {
    val body = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), payload).body
    check(body is DynamicEventBody.TerminalExited && body.terminalId == ref) { "Unexpected exit payload for ${ref.value}" }
    return body
}

/**
 * Immediately retires an un-dispatched terminal preparing ticket in PostgreSQL after Redis has
 * already frozen or rolled back [dispatchTicket]. Expires `deadline` to `pgClockTimestamp()` in
 * Level 6 first, then runs [retireEventsInStrictOrder] with `allowDeleteTerminalPreparing = true`.
 */
internal suspend fun retireTerminalPreparingInPg(
    database: PostgresDatabase,
    ref: EnvironmentTerminalRef,
    dispatchTicket: String,
    reason: String = "TERMINAL_SPAWN_FAILED",
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): Boolean {
    val eventId = DynamicEventId.Exited(ref).encode()
    val markedExpired = database.suspendTransactionRetryingDrift(dispatcher) {
        val row = lockDynamicEventsAscending(listOf(eventId))[eventId] ?: return@suspendTransactionRetryingDrift false
        val rawPayload = row.payloadJson
        if (!row.isTerminalPreparing || rawPayload == null) return@suspendTransactionRetryingDrift false
        val preparing = DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), rawPayload)
        if (preparing.dispatchTicket != dispatchTicket) return@suspendTransactionRetryingDrift false
        val pgNow = pgClockTimestamp()
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            UPDATE dynamic_events
            SET deadline = LEAST(deadline, ?)
            WHERE event_id = ? AND occurred_at IS NULL AND deadline IS NOT NULL
            """.trimIndent(),
        ).use { stmt ->
            stmt.setObject(1, pgNow.toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.setString(2, eventId)
            stmt.executeUpdate() == 1
        }
    }
    if (!markedExpired) return false
    return database.suspendTransactionRetryingDrift(dispatcher) {
        retireEventsInStrictOrder(
            agents = PostgresAgentTransactions,
            schema = database.config.schema,
            retiringEventIds = setOf(eventId),
            reason = reason,
            now = pgClockTimestamp(),
            allowDeleteTerminalPreparing = true,
        )
    }
}
