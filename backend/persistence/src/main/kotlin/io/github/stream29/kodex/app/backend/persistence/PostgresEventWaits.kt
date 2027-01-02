package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.agentScopeSql
import io.github.stream29.kodex.agentstorage.postgres.bindAgentScope
import io.github.stream29.kodex.agentstorage.postgres.findPendingAsks
import io.github.stream29.kodex.agentstorage.postgres.lockAgentAccess
import io.github.stream29.kodex.agentstorage.postgres.parsePostgresTurnStatus
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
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
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

/** External and managed observers register local wakeups before the first authoritative read; neither registers listeners or jobs. */
public class PostgresEventWaits(
    private val database: PostgresDatabase,
    private val hub: CloudCommitHints,
    private val terminalPending: suspend (Set<ScriptRunRef>) -> Set<ScriptRunRef>,
) {
    public suspend fun isAcpRunner(agent: AgentId): Boolean? =
        database.suspendTransaction {
            if (!canObserve(agent)) return@suspendTransaction null
            database.agentLocks.isAcpRunner(this, agent)
        }

    public suspend fun await(targets: List<DynamicEventId>, timeout: Duration?): EventOutcome {
        require(targets.isNotEmpty())
        val caller = originalAgentCaller()
        val started = TimeSource.Monotonic.markNow()
        val encoded = targets.distinct().map { it to it.encode() }
        val ids = encoded.map { it.second }
        val refs = targets.mapNotNullTo(hashSetOf()) { (it as? DynamicEventId.Exited)?.ref }
        return hub.withDynamicEventWakeups(ids) { wake ->
            var result = inspect(encoded, ids, refs, caller)
            while (result == null) {
                val remaining = timeout?.minus(started.elapsedNow()) ?: Duration.INFINITE
                if (remaining <= Duration.ZERO) return@withDynamicEventWakeups EventOutcome.TimedOut("await.timeout", Clock.System.now())
                withTimeoutOrNull(minOf(remaining, 1.seconds)) { wake.receive() }
                result = inspect(encoded, ids, refs, caller)
            }
            // Includes a synthesized stop and facts frozen before the state queries.
            database.suspendTransaction { inaccessible(ids, caller) } ?: result
        }
    }

    public suspend fun awaitManaged(
        agent: AgentId,
        targets: List<DynamicEventId>,
        timeout: Duration,
        message: String?,
        turns: TurnStore,
    ): EventOutcome? {
        val caller = originalAgentCaller()
        val ids = targets.map { it.encode() }
        database.suspendTransaction { inaccessible(ids, caller, agent) }?.let { return it }
        val active = turns.getTurnState(agent) as? TurnState.Active
        val turn = active?.turnClock
        if (turn == null || active.phase !is TurnPhase.RequestLlm) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE, "No active ACP prompt turn for Agent $agent.")
        }
        // The runner or turn can change between CLI dispatch and collection of the SSE stream.
        val current = database.suspendTransaction {
            if (!canObserve(agent)) return@suspendTransaction null
            database.agentLocks.isAcpRunner(this, agent, turn)
        }
            ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        if (!current) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        return coroutineScope {
            val ended = async {
                turns.subscribeTurnState(agent).first {
                    it !is TurnState.Active || it.leaseId != active.leaseId || it.phase !is TurnPhase.RequestLlm
                }
            }
            val refs = targets.mapNotNullTo(hashSetOf()) { (it as? DynamicEventId.Exited)?.ref }
            val result = async { observeManaged(agent, ids, refs, timeout, message, caller) }
            try {
                select<EventOutcome?> {
                    ended.onAwait { null }
                    result.onAwait { outcome ->
                        // An owner Steer can defer delivery of the original occurrence until the deadline.
                        database.suspendTransaction { inaccessible(ids, caller, agent) } ?: outcome
                    }
                }
            } finally {
                coroutineContext.cancelChildren()
            }
        }
    }

    private suspend fun observeManaged(
        agent: AgentId,
        ids: List<String>,
        refs: Set<ScriptRunRef>,
        timeout: Duration,
        message: String?,
        caller: UserContext,
    ): EventOutcome {
        fun timedOut() = EventOutcome.TimedOut("await.timeout", Clock.System.now(), message)
        if (ids.isEmpty()) {
            delay(timeout)
            return timedOut()
        }
        val started = TimeSource.Monotonic.markNow()
        suspend fun read(): Pair<EventOutcome.Retired?, PendingEvent?> {
            val missing = missingExits(refs)
            return database.suspendTransaction {
                inaccessible(ids, caller, agent)?.let { return@suspendTransaction it to null }
                PostgresEventLedger(this).inspectEvents(ids, missing)
            }
        }
        return hub.withDynamicEventWakeups(ids) { wake ->
            // A retry must see an already committed fact, even when the caller owns it.
            val (denied, first) = read()
            (denied ?: first?.toOccurredOrNull())?.let { return@withDynamicEventWakeups it }
            do {
                val remaining = timeout - started.elapsedNow()
                if (remaining.isPositive()) withTimeoutOrNull(minOf(remaining, 1.seconds)) { wake.receive() }
                // A query started before the deadline can finish after it with an older snapshot.
                val finalRead = started.elapsedNow() >= timeout
                val (retired, hit) = read()
                if (retired != null) return@withDynamicEventWakeups retired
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

    // Redis drops provenance only after PG commit. A missing or inaccessible pending ref
    // can be satisfied only by an independently authorized retained exit.
    private suspend fun missingExits(refs: Set<ScriptRunRef>): Set<ScriptRunRef> =
        if (refs.isEmpty()) emptySet() else refs - terminalPending(refs)

    private suspend fun inspect(
        encoded: List<Pair<DynamicEventId, String>>,
        ids: List<String>,
        refs: Set<ScriptRunRef>,
        caller: UserContext,
    ): EventOutcome? {
        val missing = missingExits(refs)
        return database.suspendTransaction {
            inaccessible(ids, caller)?.let { return@suspendTransaction it }
            val ledger = PostgresEventLedger(this)
            val jdbc = connection.connection as Connection
            val (denied, hit) = ledger.inspectEvents(ids, missing)
            if (denied != null) return@suspendTransaction denied
            // Only a synthesizable earlier stop can outrank a fact frozen by the first read.
            val candidates = if (hit == null) encoded else {
                encoded.subList(0, ids.indexOf(hit.eventId)).filter { it.first is DynamicEventId.Stopped }
            }
            if (candidates.isEmpty()) return@suspendTransaction hit?.toOccurredOrNull()
            val states = jdbc.readWaitStates(candidates.mapNotNullTo(hashSetOf()) { (target, _) ->
                when (target) {
                    is DynamicEventId.Exited -> null
                    is DynamicEventId.Resolved -> target.agent
                    is DynamicEventId.Completed -> target.agent
                    is DynamicEventId.Stopped -> target.agent
                }
            })
            val pendingAsks = jdbc.findPendingAsks(candidates.mapNotNull { (target, _) ->
                if (target is DynamicEventId.Resolved && states[target.agent]?.revertClock == target.revertClock.value) {
                    target.agent to target.ask
                } else null
            })
            val recheck = mutableListOf<String>()
            var retired: EventOutcome.Retired? = null
            for ((target, id) in candidates) {
                val reason = when (target) {
                    is DynamicEventId.Exited -> null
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

private fun PostgresEventLedger.inspectEvents(
    ids: List<String>,
    missing: Set<ScriptRunRef>,
): Pair<EventOutcome.Retired?, PendingEvent?> {
    val rows = readOccurred(ids)
    for (ref in missing) {
        val id = DynamicEventId.Exited(ref).encode()
        if (id !in rows) return EventOutcome.Retired(id, "TERMINAL_UNAVAILABLE") to null
    }
    return null to ids.firstNotNullOfOrNull(rows::get)
}

private fun PostgresEventLedger.firstOccurred(ids: List<String>): PendingEvent? {
    val rows = readOccurred(ids)
    return ids.firstNotNullOfOrNull(rows::get)
}

private fun JdbcTransaction.canObserve(agent: AgentId): Boolean =
    lockAgentAccess(agent, AgentAction.Observe) != null

private fun JdbcTransaction.inaccessible(
    ids: List<String>,
    caller: UserContext,
    listener: AgentId? = null,
): EventOutcome.Retired? {
    if (listener != null && !canObserve(listener)) rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
    val visible = (connection.connection as Connection).visibleEventIds(ids, caller)
    return ids.firstOrNull { it !in visible }?.let {
        EventOutcome.Retired(it, if (it.startsWith("terminal:")) "TERMINAL_UNAVAILABLE" else "AGENT_NOT_FOUND")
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
            """SELECT a.agent_id, a.revert_clock, a.turn_clock, a.turn_status FROM agents a
               JOIN users u ON u.user_id = a.owner_user_id AND u.tenant_id = a.tenant_id
               WHERE a.agent_id = ANY(?) AND ${agentScopeSql("a")} AND u.deleting_at IS NULL""",
        ).use { stmt ->
            stmt.setArray(1, ids)
            stmt.bindAgentScope(2, AgentAction.Observe)
            stmt.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        val agentId = AgentId(rows.getInt(1))
                        val turnClock = rows.getLong(3)
                        val turnStatus = parsePostgresTurnStatus(rows.getString(4), TurnClock(turnClock), agentId)
                        put(agentId, AgentWaitState(rows.getLong(2), turnClock, turnStatus != TurnStatus.Parked))
                    }
                }
            }
        }
    } finally {
        ids.free()
    }
}
