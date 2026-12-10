package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** Writes the answer, its routed event, and (for an asynchronous ask) its continuation atomically. */
public fun interface AskUserAnswerTransaction {
    public suspend fun answer(
        storage: KodexAgentStorage,
        askId: AskId,
        response: RequestUserInputResponse,
    ): AskUserEntry
}

internal data class AskUserAnswerEffects(
    val eventKey: String,
    val payload: JsonElement,
    val steer: TurnControl.Steer?,
)

internal fun askUserAnswerEffects(
    agentId: AgentId,
    answered: AskUserEntry,
    revertClock: RevertClock,
): AskUserAnswerEffects {
    val askId = answered.askId
    val response = checkNotNull(answered.answer).response
    val steer = when (answered.deliveryMode) {
        AskUserDeliveryMode.SynchronousCli -> null
        AskUserDeliveryMode.SteerTurn -> TurnControl.Steer(
            commandId = "ask-answer:${agentId.value}:${revertClock.value}:${askId.value}",
            targetEpoch = revertClock,
            events = listOf(StableAskUserEvent(askId, answered.questions, response)),
        )
    }
    return AskUserAnswerEffects(
        eventKey = "ask_user:${agentId.value}:${askId.value}:answered",
        payload = TurnControlJson.encodeToJsonElement(RequestUserInputResponse.serializer(), response),
        steer = steer,
    )
}
