package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.eventbus.contract.*
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import kotlin.time.Duration
import kotlin.time.Instant

/** Binds all operations to an existing transaction. No nested commits or connection acquisition. */
public class PostgresEventLedger(
    private val tx: JdbcTransaction, private val schema: String, private val agents: AgentTxLockPort,
) : EventLedger {
    override fun emit(
        eventId: String, payload: DynamicEventRecordPayload, now: Instant, allowInsertOnEmit: Boolean,
        expectedDispatchTicket: String?, epochlessOwnerSteer: Boolean, ownerTargetEpochOverride: RevertClock?,
        eventRetention: Duration,
    ): EmitDynamicEventResult = tx.emitDynamicEventInTx(
        agents, schema, eventId, payload, now, allowInsertOnEmit, expectedDispatchTicket,
        epochlessOwnerSteer, ownerTargetEpochOverride, eventRetention,
    )

    override fun retire(eventIds: Set<String>, reason: String, now: Instant, allowDeleteTerminalPreparing: Boolean): Boolean =
        tx.retireEventsInStrictOrder(agents, schema, eventIds, reason, now, allowDeleteTerminalPreparing = allowDeleteTerminalPreparing)

    override fun registerOwnerInterest(eventId: String, ownerAgentId: AgentId, ownerEpoch: RevertClock?): Unit =
        tx.registerOwnerInterestInTx(eventId, ownerAgentId, ownerEpoch)

    override fun enqueueDirectWakeup(agentId: AgentId, command: TurnControl, eventId: String?, createdAt: Instant?): Unit =
        tx.insertWakeupOutboxInTx(schema, agentId, command, eventId, createdAt)
}
