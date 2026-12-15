package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

/** Stateless ingress for external Agent events. Admission never creates an execution owner. */
public interface AgentEventBus {
    /** Queue ingress for interactive and system controls. */
    public val controlSubmission: AgentControlSubmission

    /** An empty [content] is a no-op. */
    public suspend fun submitUserMessage(agentId: AgentId, content: List<ContentItem>)

    /** Writes only the parallel AskUser track (and registers `Resolved` Pending/Owner); does not interrupt a turn. */
    public suspend fun createAskUser(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
    ): AskUserEntry

    /**
     * Atomically records the first answer via the unified `Resolved` ledger transition. Only an
     * asynchronous ([AskUserDeliveryMode.SteerTurn]) question records an Owner outbox wakeup.
     *
     * @throws AskUserEntryNotFound if [askId] does not exist in the current generation.
     * @throws AskUserAlreadyAnswered if [askId] has already been answered.
     */
    public suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
        expectedRevertClock: RevertClock? = null,
    ): AskUserEntry
}
