package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import java.sql.Connection
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.withTimeoutOrNull

/** External observers share one LISTEN connection; neither a listener row nor a job is required. */
public class PostgresEventWaits(
    private val database: PostgresDatabase,
    private val hub: PostgresListenHub,
    private val terminalPending: suspend (EnvironmentTerminalRef) -> Boolean,
) {
    public suspend fun await(targets: List<DynamicEventId>, timeout: Duration?): EventOutcome {
        require(targets.isNotEmpty())
        val started = TimeSource.Monotonic.markNow()
        // Register all canonical event IDs synchronously before inspecting durable state.
        // The hub pulses all waiters when LISTEN connects or reconnects.
        return hub.withDynamicEventWakeups(targets.map { it.encode() }) { wake ->
            var result = inspect(targets)
            while (result == null) {
                val remaining = timeout?.minus(started.elapsedNow()) ?: Duration.INFINITE
                if (remaining <= Duration.ZERO) return@withDynamicEventWakeups EventOutcome.TimedOut("await.timeout", Clock.System.now())
                withTimeoutOrNull(minOf(remaining, 1.seconds)) { wake.receive() }
                result = inspect(targets)
            }
            result
        }
    }

    private suspend fun inspect(targets: List<DynamicEventId>): EventOutcome? {
        // Redis drops provenance only after PG commit. Read it first to avoid retiring an exit in flight.
        val absent = targets.filterIsInstance<DynamicEventId.Exited>().filterNot { terminalPending(it.ref) }.toSet()
        return database.suspendTransaction {
            val ledger = PostgresEventLedger(this, database.schema)
            val jdbc = connection.connection as Connection
            var retired: EventOutcome.Retired? = null
            for (target in targets) {
                val id = target.encode()
                val row = ledger.read(id)
                row?.occurrence()?.let { return@suspendTransaction it }
                val reason = when (target) {
                    is DynamicEventId.Exited -> if (target in absent) "TERMINAL_UNAVAILABLE" else null
                    is DynamicEventId.Resolved -> when {
                        database.agentLocks.currentEpoch(this, target.agent) != target.epoch -> "STALE_GENERATION"
                        database.agentLocks.latestAsks(this, target.agent).none { it.askId == target.ask && it.isPending } ->
                            "ASK_UNAVAILABLE"
                        else -> null
                    }
                    is DynamicEventId.Completed ->
                        if (database.agentLocks.currentEpoch(this, target.agent) == null) "AGENT_NOT_FOUND" else null
                    is DynamicEventId.Stopped -> {
                        val turnInfo = jdbc.prepareStatement("SELECT turn_clock, turn_open FROM agents WHERE agent_id = ?").use {
                            it.setInt(1, target.agent.value)
                            it.executeQuery().use { rows ->
                                if (rows.next()) rows.getLong(1) to rows.getBoolean(2) else null
                            }
                        }
                        if (turnInfo == null) {
                            "AGENT_NOT_FOUND"
                        } else {
                            val (clock, open) = turnInfo
                            val lastStopped = if (open) clock - 1L else clock
                            when {
                                target.turn.value <= lastStopped -> {
                                    ledger.read(id)?.occurrence()?.let { return@suspendTransaction it }
                                    val stopped = DynamicEventRecordPayload(
                                        authScope = DynamicEventAuthScope(agentId = target.agent),
                                        body = DynamicEventBody.AgentStopped(target.agent, target.turn),
                                    )
                                    return@suspendTransaction EventOutcome.Occurred(
                                        id,
                                        payloadJson = DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), stopped),
                                    )
                                }
                                target.turn.value - 1L > clock -> "UNISSUED_GENERATION"
                                else -> null
                            }
                        }
                    }
                }
                if (reason != null) {
                    // The target may have settled between the initial read and the retirement check.
                    ledger.read(id)?.occurrence()?.let { return@suspendTransaction it }
                    if (retired == null) retired = EventOutcome.Retired(id, reason)
                }
            }
            retired
        }
    }

    private fun PendingEvent.occurrence(): EventOutcome.Occurred? = payload?.let {
        EventOutcome.Occurred(
            eventId, deadline?.minus(DefaultOccurredEventRetention),
            DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), it), it.ownerAgentId,
        )
    }
}
