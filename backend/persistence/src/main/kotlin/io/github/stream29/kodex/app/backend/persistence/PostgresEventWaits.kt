package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.activeAgentOwner
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.agentstorage.postgres.findPendingAsks
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import java.sql.Connection
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** External and managed observers share one LISTEN connection; neither registers listeners or jobs. */
public class PostgresEventWaits(
    private val database: PostgresDatabase,
    private val hub: PostgresListenHub,
    private val terminalPending: suspend (Set<EnvironmentTerminalRef>) -> Set<EnvironmentTerminalRef>,
) {
    public suspend fun isAcpRunner(agent: AgentId): Boolean? =
        database.suspendTransaction { database.agentLocks.isAcpRunner(this, agent) }

    public suspend fun await(targets: List<DynamicEventId>, timeout: Duration?): EventOutcome {
        require(targets.isNotEmpty())
        val started = TimeSource.Monotonic.markNow()
        val encoded = targets.distinct().map { it to it.encode() }
        val ids = encoded.map { it.second }
        val refs = targets.mapNotNullTo(hashSetOf()) { (it as? DynamicEventId.Exited)?.ref }
        return hub.withDynamicEventWakeups(ids) { wake ->
            var result = inspect(encoded, ids, refs)
            while (result == null) {
                val remaining = timeout?.minus(started.elapsedNow()) ?: Duration.INFINITE
                if (remaining <= Duration.ZERO) return@withDynamicEventWakeups EventOutcome.TimedOut("await.timeout", Clock.System.now())
                withTimeoutOrNull(minOf(remaining, 1.seconds)) { wake.receive() }
                result = inspect(encoded, ids, refs)
            }
            result
        }
    }

    public suspend fun awaitManaged(
        agent: AgentId,
        targets: List<DynamicEventId>,
        timeout: Duration,
        message: String?,
        turns: TurnStore,
    ): EventOutcome? {
        val caller = currentUser()
        if (database.activeAgentOwner(agent)?.tenantId != caller.tenantId) rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        val active = turns.getTurnState(agent) as? TurnState.Active
        val turn = active?.turnClock
        if (turn == null || active.phase !is TurnPhase.RequestLlm) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE, "No active ACP prompt turn for Agent $agent.")
        }
        // The runner or turn can change between CLI dispatch and collection of the SSE stream.
        val current = database.suspendTransaction { database.agentLocks.isAcpRunner(this, agent, turn) }
            ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        if (!current) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        return coroutineScope {
            val ended = async {
                turns.subscribeTurnState(agent).first {
                    it !is TurnState.Active || it.leaseId != active.leaseId || it.phase !is TurnPhase.RequestLlm
                }
            }
            val result = async { observeManaged(agent, targets.map { it.encode() }, timeout, message) }
            try {
                select<EventOutcome?> {
                    ended.onAwait { null }
                    result.onAwait { it }
                }
            } finally {
                coroutineContext.cancelChildren()
            }
        }
    }

    private suspend fun observeManaged(
        agent: AgentId,
        ids: List<String>,
        timeout: Duration,
        message: String?,
    ): EventOutcome {
        fun timedOut() = EventOutcome.TimedOut("await.timeout", Clock.System.now(), message)
        if (ids.isEmpty()) {
            delay(timeout)
            return timedOut()
        }
        val started = TimeSource.Monotonic.markNow()
        suspend fun read() = database.suspendTransaction { PostgresEventLedger(this, database.schema).firstOccurred(ids) }
        return hub.withDynamicEventWakeups(ids) { wake ->
            // A retry must see an already committed fact, even when the caller owns it.
            read()?.toOccurredOrNull()?.let { return@withDynamicEventWakeups it }
            do {
                val remaining = timeout - started.elapsedNow()
                if (remaining.isPositive()) withTimeoutOrNull(minOf(remaining, 1.seconds)) { wake.receive() }
                // A query started before the deadline can finish after it with an older snapshot.
                val finalRead = started.elapsedNow() >= timeout
                val hit = read()
                if (hit != null) {
                    val payload = checkNotNull(hit.payload)
                    val occurred = checkNotNull(hit.toOccurredOrNull())
                    if (payload.ownerAgentId == agent && payload.toOwnerSteerableOrNull() != null) {
                        // The same commit enqueued an owner Steer. Let cancellation win, retaining the
                        // frozen occurrence as the deadline fallback even if its address is reused.
                        delay(timeout - started.elapsedNow())
                    }
                    return@withDynamicEventWakeups occurred
                }
            } while (!finalRead)
            timedOut()
        }
    }

    private suspend fun inspect(
        encoded: List<Pair<DynamicEventId, String>>,
        ids: List<String>,
        refs: Set<EnvironmentTerminalRef>,
    ): EventOutcome? {
        // Redis drops provenance only after PG commit. Read it first to avoid retiring an exit in flight.
        val pendingExits = if (refs.isEmpty()) emptySet() else terminalPending(refs)
        return database.suspendTransaction {
            val ledger = PostgresEventLedger(this, database.schema)
            val jdbc = connection.connection as Connection
            val hit = ledger.firstOccurred(ids)
            // Only a synthesizable earlier stop can outrank a fact frozen by the first read.
            val candidates = if (hit == null) encoded else {
                encoded.subList(0, ids.indexOf(hit.eventId)).filter { it.first is DynamicEventId.Stopped }
            }
            if (candidates.isEmpty()) return@suspendTransaction hit?.toOccurredOrNull()
            val states = jdbc.readWaitStates(candidates.mapNotNullTo(hashSetOf()) { (target, _) ->
                when (target) {
                    is DynamicEventId.Exited -> target.ref.parseAgentAddressOrNull()?.agentId?.let(::AgentId)
                    is DynamicEventId.Resolved -> target.agent
                    is DynamicEventId.Completed -> target.agent
                    is DynamicEventId.Stopped -> target.agent
                }
            })
            // Redis provenance alone cannot authorize a wait. CLI terminals have a tenant-bound
            // reservation in pending_events; agent terminals inherit the creator's tenant.
            val reserved = jdbc.reservedExits(pendingExits)
            val pendingAsks = jdbc.findPendingAsks(candidates.mapNotNull { (target, _) ->
                if (target is DynamicEventId.Resolved && states[target.agent]?.revertClock == target.revertClock.value) {
                    target.agent to target.ask
                } else null
            })
            val recheck = mutableListOf<String>()
            var retired: EventOutcome.Retired? = null
            for ((target, id) in candidates) {
                val reason = when (target) {
                    is DynamicEventId.Exited -> {
                        val creator = target.ref.parseAgentAddressOrNull()?.agentId?.let(::AgentId)
                        val visible = if (creator != null) creator in states else id in reserved
                        if (!visible || target.ref !in pendingExits) "TERMINAL_UNAVAILABLE" else null
                    }
                    is DynamicEventId.Resolved -> {
                        val state = states[target.agent]
                        when {
                            state == null -> "AGENT_NOT_FOUND"
                            target.revertClock.value < state.revertClock -> "STALE_GENERATION"
                            target.revertClock.value > state.revertClock -> "UNISSUED_GENERATION"
                            (target.agent to target.ask) !in pendingAsks -> "ASK_UNAVAILABLE"
                            else -> null
                        }
                    }
                    is DynamicEventId.Completed ->
                        if (target.agent !in states) "AGENT_NOT_FOUND" else null
                    is DynamicEventId.Stopped -> {
                        val state = states[target.agent]
                        when {
                            state == null -> "AGENT_NOT_FOUND"
                            target.turn.value <= state.lastStopped -> {
                                recheck += id
                                return@suspendTransaction ledger.firstOccurred(recheck)?.toOccurredOrNull()
                                    ?: DynamicEventBody.AgentStopped(target.agent, target.turn).toOccurred(id)
                            }
                            target.turn.value - 1L > state.clock -> "UNISSUED_GENERATION"
                            else -> null
                        }
                    }
                }
                if (hit == null && reason != null) {
                    recheck += id
                    if (retired == null) retired = EventOutcome.Retired(id, reason)
                }
            }
            // Under READ COMMITTED any candidate may have settled during the state queries.
            (hit ?: ledger.firstOccurred(recheck))?.toOccurredOrNull() ?: retired
        }
    }
}

private fun PostgresEventLedger.firstOccurred(ids: List<String>): PendingEvent? {
    val rows = readOccurred(ids)
    return ids.firstNotNullOfOrNull(rows::get)
}

private fun Connection.reservedExits(refs: Set<EnvironmentTerminalRef>): Set<String> {
    val ids = refs.filter { it.parseAgentAddressOrNull() == null }.map { DynamicEventId.Exited(it).encode() }
    if (ids.isEmpty()) return emptySet()
    return prepareStatement("SELECT event_id FROM pending_events WHERE tenant_id = ? AND event_id = ANY(?)").use { stmt ->
        stmt.setString(1, currentUser().tenantId.value)
        stmt.setObject(2, ids.toTypedArray())
        stmt.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
    }
}

private data class AgentWaitState(val revertClock: Long, val clock: Long, val open: Boolean) {
    val lastStopped: Long get() = if (open) clock - 1L else clock
}

private fun Connection.readWaitStates(agents: Set<AgentId>): Map<AgentId, AgentWaitState> {
    if (agents.isEmpty()) return emptyMap()
    val ids = createArrayOf("integer", agents.map { it.value }.toTypedArray())
    try {
        return prepareStatement(
            """SELECT a.agent_id, a.revert_clock, a.turn_clock, a.turn_open FROM agents a
               JOIN users u ON u.user_id = a.owner_user_id AND u.tenant_id = a.tenant_id
               WHERE a.agent_id = ANY(?) AND a.tenant_id = ? AND u.deleting_at IS NULL""",
        ).use { stmt ->
            stmt.setArray(1, ids)
            stmt.setString(2, currentUser().tenantId.value)
            stmt.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        put(AgentId(rows.getInt(1)), AgentWaitState(rows.getLong(2), rows.getLong(3), rows.getBoolean(4)))
                    }
                }
            }
        }
    } finally {
        ids.free()
    }
}
