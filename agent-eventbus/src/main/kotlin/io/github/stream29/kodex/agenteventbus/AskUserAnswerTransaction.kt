package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

/**
 * Writes the first answer and its unified `Resolved` event/outbox effects atomically under the
 * agent's write lock, fencing against [expectedRevertClock] when supplied.
 */
public fun interface AskUserAnswerTransaction {
    public suspend fun answer(
        storage: KodexAgentStorage,
        askId: AskId,
        response: RequestUserInputResponse,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry

    public suspend fun answer(
        storage: KodexAgentStorage,
        askId: AskId,
        response: RequestUserInputResponse,
    ): AskUserEntry = answer(storage, askId, response, expectedRevertClock = null)
}
