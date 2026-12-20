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
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first

/** External observers share one LISTEN connection; neither a listener row nor a job is required. */
public class PostgresEventWaits(
    private val database: PostgresDatabase,
    private val hub: PostgresListenHub,
    private val terminalPending: suspend (EnvironmentTerminalRef) -> Boolean,
) {
    public suspend fun await(targets: List<DynamicEventId>, timeout: Duration?): EventOutcome = coroutineScope {
        require(targets.isNotEmpty())
        val started = TimeSource.Monotonic.markNow()
        val wake = Channel<Unit>(Channel.CONFLATED)
        // Subscribe before inspecting durable state. The hub pulses again on reconnect.
        val signals = launch(start = CoroutineStart.UNDISPATCHED) {
            hub.dynamicEventWakeups.collect { wake.trySend(Unit) }
        }
        try {
            hub.status.first { it != PostgresListenStatus.Stopped && it != PostgresListenStatus.Connecting }
            var result = inspect(targets)
            while (result == null) {
                val remaining = timeout?.minus(started.elapsedNow()) ?: Duration.INFINITE
                if (remaining <= Duration.ZERO) return@coroutineScope EventOutcome.TimedOut("await.timeout", Clock.System.now())
                withTimeoutOrNull(minOf(remaining, 1.seconds)) { wake.receive() }
                result = inspect(targets)
            }
            result
        } finally {
            signals.cancel()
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
                        val clock = jdbc.prepareStatement("SELECT turn_clock FROM agents WHERE agent_id = ?").use {
                            it.setInt(1, target.agent.value)
                            it.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
                        }
                        when {
                            clock == null -> "AGENT_NOT_FOUND"
                            target.turn.value < clock || row == null && target.turn.value == clock -> {
                                // beginTurn may have inserted the pending row between the two reads.
                                val latest = ledger.read(id)
                                latest?.occurrence()?.let { return@suspendTransaction it }
                                if (latest != null && clock == target.turn.value) continue
                                val stopped = DynamicEventRecordPayload(
                                    authScope = DynamicEventAuthScope(agentId = target.agent),
                                    body = DynamicEventBody.AgentStopped(target.agent, target.turn),
                                )
                                return@suspendTransaction EventOutcome.Occurred(
                                    id, payloadJson = DynamicEventJson.encodeToString(DynamicEventRecordPayload.serializer(), stopped),
                                )
                            }
                            target.turn.value - 1 > clock -> "UNISSUED_GENERATION"
                            else -> null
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
