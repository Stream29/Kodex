package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

/** Writes the answer and (for an asynchronous ask) its continuation atomically. */
public fun interface AskUserAnswerTransaction {
    public suspend fun answer(
        storage: KodexAgentStorage,
        askId: AskId,
        response: RequestUserInputResponse,
    ): AskUserEntry
}

internal fun askUserAnswerSteer(
    agentId: AgentId,
    answered: AskUserEntry,
    revertClock: RevertClock,
): TurnControl.Steer? = when (answered.deliveryMode) {
    AskUserDeliveryMode.SynchronousCli -> null
    AskUserDeliveryMode.SteerTurn -> TurnControl.Steer(
        commandId = "ask-answer:${agentId.value}:${revertClock.value}:${answered.askId.value}",
        targetEpoch = revertClock,
        events = listOf(StableAskUserEvent(answered.askId, answered.questions, checkNotNull(answered.answer).response)),
    )
}
