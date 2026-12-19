package io.github.stream29.kodex.tool.requestuserinput

import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.eventbus.contract.*
import java.util.UUID

public class AskWaits(
    private val agent: AskOperations,
    private val events: EventAwaitService,
    private val createAttached: suspend (MutableKodexAgentStorage, RequestUserInputArgs, String, String, String, RevertClock) -> CreatedAskWithCreatorWait,
) {
    public suspend fun create(
        target: AgentId, questions: RequestUserInputArgs, principal: String, invocationId: String?,
    ): CreatedAskWithCreatorWait = agent.createAskUserAndNotify(target) { storage, epoch ->
        val result = createAttached(storage, questions, principal, invocationId ?: newId(), newId(), epoch)
        result.entry to result
    }

    public suspend fun observe(
        target: AgentId, ask: AskId, principal: String, authorizer: DynamicEventAuthorizer,
    ): RegisterExternalWaitResult = agent.awaitAskUserAnswer(target, ask) { epoch ->
        events.awaitExternal(principal, listOf(DynamicEventId.Resolved(target, epoch, ask).encode()), null, authorizer, newId())
    }

    private fun newId() = UUID.randomUUID().toString()
}
