package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentruntime.contract.AwaitTarget
import io.github.stream29.kodex.agentruntime.contract.EventRouter
import io.github.stream29.kodex.agentruntime.contract.EventSelection
import io.github.stream29.kodex.agentruntime.contract.EventSelectionRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventAwaitRequest
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventRouter as StorageEventRouter
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventRouterNotifications
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventSelectResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import java.sql.Connection
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/** Adapts the shared PostgreSQL router and its caller-owned LISTEN connection for TurnRunner. */
public class PostgresRuntimeEventRouter(
    private val database: PostgresDatabase,
    private val router: StorageEventRouter,
    private val notifications: EventRouterNotifications,
) : EventRouter {
    public override suspend fun await(request: EventSelectionRequest): EventSelection =
        router.await(
            EventAwaitRequest(
                selectGroupId = UUID.fromString(request.groupId),
                eventKeys = request.eventKeys,
                agentId = request.target?.agentId,
                epoch = request.target?.revertClock?.value,
                pendingCallId = request.target?.pendingCallId,
                timeoutAt = request.timeoutAt,
                expiresAt = request.expiresAt,
            ),
        ).toRuntimeSelection()

    public override fun observe(groupId: String): Flow<EventSelection?> = flow {
        val id = UUID.fromString(groupId)
        notifications.withSubscription(id) { changes ->
            var emittedPending = false
            while (true) {
                val current = router.read(id)?.toRuntimeSelection()
                if (current != EventSelection.Pending) {
                    emit(current)
                    break
                }
                if (!emittedPending) {
                    emit(current)
                    emittedPending = true
                }
                // Storage reverts also cancel groups directly, without a LISTEN notification.
                if (withTimeoutOrNull(1.seconds) { changes.receiveCatching().isClosed } == true) break
            }
        }
    }

    public override suspend fun emit(key: String, payload: JsonElement): Unit = router.emit(key, payload)

    public override suspend fun cancelWaitersForAgent(agentId: AgentId, target: AwaitTarget?) {
        if (target == null) {
            router.cancelWaitersForAgent(agentId)
            return
        }
        require(target.agentId == agentId) { "Await target belongs to another Agent." }
        // The storage router currently exposes only Agent-wide cancellation. Follow its owner,
        // group, waiter lock order, but keep other calls and reverts out of this transition.
        database.suspendTransaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                WITH owner AS MATERIALIZED (
                    SELECT agent_id FROM agents WHERE agent_id = ? FOR NO KEY UPDATE
                ), locked_groups AS MATERIALIZED (
                    SELECT g.select_group_id FROM await_select_groups g JOIN owner USING (agent_id)
                    WHERE g.expected_cache_nonce = ? AND g.pending_call_id = ? AND g.status = 'PENDING'
                    ORDER BY g.select_group_id FOR UPDATE OF g
                ), cancelled AS (
                    UPDATE await_select_groups g SET status = 'CANCELLED', updated_at = statement_timestamp()
                    FROM locked_groups l WHERE g.select_group_id = l.select_group_id
                    RETURNING g.select_group_id
                ), locked_waiters AS MATERIALIZED (
                    SELECT w.id FROM pending_event_waiters w JOIN cancelled USING (select_group_id)
                    ORDER BY w.id FOR UPDATE OF w
                ), removed AS (
                    DELETE FROM pending_event_waiters w USING locked_waiters l WHERE w.id = l.id
                )
                SELECT pg_notify(?, select_group_id::text), pg_notify(?, '') FROM cancelled
                """.trimIndent(),
            ).use {
                it.setInt(1, agentId.value)
                it.setLong(2, target.revertClock.value)
                it.setString(3, target.pendingCallId)
                it.setString(4, router.groupChangedChannel)
                it.setString(5, router.deadlinesChangedChannel)
                it.executeQuery().close()
            }
        }
    }
}

private fun EventSelectResult.toRuntimeSelection(): EventSelection = when (this) {
    EventSelectResult.Pending -> EventSelection.Pending
    EventSelectResult.Cancelled -> EventSelection.Cancelled
    is EventSelectResult.Won -> if (eventKey == StorageEventRouter.TIMEOUT_EVENT_KEY) {
        EventSelection.Won.Timeout
    } else {
        EventSelection.Won.Event(eventKey, payload)
    }
}
