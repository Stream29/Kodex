package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

public fun AgentEventBus(
    agents: AgentReadService,
    turnStore: TurnStore,
    answerTransaction: AskUserAnswerTransaction,
    checkAdmission: () -> Unit = {},
): AgentEventBus = StatelessAgentEventBus(
    agents,
    AgentControlSubmission(agents, turnStore, checkAdmission),
    answerTransaction,
    checkAdmission,
)

private class StatelessAgentEventBus(
    private val agents: AgentReadService,
    override val controlSubmission: AgentControlSubmission,
    private val answerTransaction: AskUserAnswerTransaction,
    private val checkAdmission: () -> Unit,
) : AgentEventBus {
    override suspend fun submitUserMessage(agentId: AgentId, content: List<ContentItem>) {
        if (content.isNotEmpty()) controlSubmission.submitSteer(agentId, StableUserMessage(content))
    }

    override suspend fun createAskUser(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry {
        val storage = requireStorage(agentId)
        check(storage is MutableKodexAgentStorage) { "Agent $agentId storage is read-only." }
        return storage.createAskUser(questions, deliveryMode = deliveryMode)
    }

    override suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = answerTransaction.answer(requireStorage(agentId), askId, response, expectedRevertClock)

    private suspend fun requireStorage(agentId: AgentId): KodexAgentStorage {
        checkAdmission()
        return requireNotNull(agents.getAgentStorage(agentId)) { "Agent $agentId does not exist." }
    }
}
