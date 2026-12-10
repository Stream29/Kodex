package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import kotlinx.serialization.json.JsonElement
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import kotlin.time.Clock

/**
 * The EventRouter's transaction-bound `emit` operation. It must use the supplied transaction,
 * not publish externally or open a separate transaction.
 */
public fun interface TransactionalEventEmitter {
    public fun emit(transaction: JdbcTransaction, key: String, payload: JsonElement)
}

/** Composes PostgreSQL A-track storage with the host's transaction-bound EventRouter. */
public fun postgresAskUserAnswerTransaction(
    eventRouter: TransactionalEventEmitter,
    clock: Clock = Clock.System,
): AskUserAnswerTransaction = AskUserAnswerTransaction { storage, askId, response ->
    require(storage is PostgresAgentStorage) { "The PostgreSQL answer transaction requires PostgreSQL agent storage." }
    storage.answerAskUser(askId, response, clock.now(), expectedRevertClock = null) { answered, revertClock ->
        val effects = askUserAnswerEffects(storage.agentId, answered, revertClock)
        eventRouter.emit(this, effects.eventKey, effects.payload)
        effects.steer?.let { insertAskAnswerWakeup(storage.agentId, it) }
    }
}

private fun JdbcTransaction.insertAskAnswerWakeup(agentId: AgentId, steer: TurnControl.Steer) {
    val jdbc = connection.connection as Connection
    // Encode the entire control for the outbox consumer, not just the steer event.
    val payload = TurnControlJson.encodeToString(TurnControl.serializer(), steer)
    jdbc.prepareStatement(
        """
        INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at)
        VALUES (?, ?, ?, statement_timestamp())
        ON CONFLICT (agent_id, command_id) DO NOTHING
        """.trimIndent(),
    ).use { insert ->
        insert.setInt(1, agentId.value)
        insert.setString(2, steer.commandId)
        insert.setString(3, payload)
        insert.executeUpdate()
    }
}
