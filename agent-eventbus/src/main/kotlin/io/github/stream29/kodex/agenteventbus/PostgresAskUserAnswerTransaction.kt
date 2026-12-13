package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import kotlin.time.Clock

private val logger = System.getLogger("io.github.stream29.kodex.agenteventbus.PostgresAskUserAnswerTransaction")

/**
 * Persists the answer, performs the entity-scoped reversal via [PostgresAgentStorage.answerAskUser]
 * (clearing `sessions.archived_at` for root sessions or soft-reopening `agents.completion_status`
 * for subagents under `agents -> sessions` lock order), and records any `SteerTurn` wakeup in one
 * transaction. Duplicate answers fail before any state mutation.
 * If provided, [onAfterCommit] receives the current durable head after a successful commit.
 * Publication is best-effort; the saved answer remains authoritative if publication fails.
 */
public fun postgresAskUserAnswerTransaction(
    clock: Clock = Clock.System,
    onAfterCommit: (suspend (AgentId, TimelineHead) -> Unit)? = null,
): AskUserAnswerTransaction = AskUserAnswerTransaction { storage, askId, response ->
    require(storage is PostgresAgentStorage) { "The PostgreSQL answer transaction requires PostgreSQL agent storage." }
    val answered = storage.answerAskUser(askId, response, clock.now(), expectedRevertClock = null) { entry, revertClock ->
        askUserAnswerSteer(storage.agentId, entry, revertClock)?.let { insertAskAnswerWakeup(storage.agentId, it) }
    }
    if (onAfterCommit != null) {
        try {
            onAfterCommit(storage.agentId, storage.currentHead())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.log(System.Logger.Level.WARNING, "Could not publish the AskUser answer head for ${storage.agentId}.", failure)
        }
    }
    answered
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
    exec("SELECT pg_notify(?, '')", args = listOf(TextColumnType() to outboxReadyChannel(jdbc.schema)))
}
