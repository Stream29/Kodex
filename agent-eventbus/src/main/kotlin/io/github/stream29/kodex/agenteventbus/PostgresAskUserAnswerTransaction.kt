package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import kotlinx.coroutines.CancellationException
import kotlin.time.Clock

private val logger = System.getLogger("io.github.stream29.kodex.agenteventbus.PostgresAskUserAnswerTransaction")

/**
 * Persists the first AskUser answer via [PostgresAgentStorage.answerAskUser], which atomically
 * validates `expectedRevertClock`, records `resolvedEpoch`, unarchives roots or soft-reopens
 * subagents (recording `agent_reopened`), and emits `DynamicEventId.Resolved` to the unified event
 * ledger (writing the Owner outbox iff `SteerTurn`).
 *
 * Publication via [onAfterCommit] is best-effort; the committed answer remains authoritative.
 */
public fun postgresAskUserAnswerTransaction(
    clock: Clock = Clock.System,
    onAfterCommit: (suspend (AgentId, TimelineHead) -> Unit)? = null,
): AskUserAnswerTransaction = AskUserAnswerTransaction { storage, askId, response, expectedRevertClock ->
    require(storage is PostgresAgentStorage) { "The PostgreSQL answer transaction requires PostgreSQL agent storage." }
    val answered = storage.answerAskUser(askId, response, clock.now(), expectedRevertClock = expectedRevertClock)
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
