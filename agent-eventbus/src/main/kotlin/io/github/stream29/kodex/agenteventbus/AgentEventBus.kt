package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

/** Stateless ingress for external Agent events. Admission never creates an execution owner. */
public interface AgentEventBus {
    /** Queue ingress, including [AgentControlSubmission.submitTerminalExited] for terminal outbox delivery. */
    public val controlSubmission: AgentControlSubmission

    /** An empty [content] is a no-op. */
    public suspend fun submitUserMessage(agentId: AgentId, content: List<ContentItem>)

    /** Queues a completion notice unless the parent is itself a completed subagent. */
    public suspend fun submitSubagentCompletion(parentAgentId: AgentId, childAgentId: AgentId)

    /** Writes only the parallel AskUser track; does not enqueue a control or interrupt a turn. */
    public suspend fun createAskUser(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
    ): AskUserEntry

    /**
     * Atomically records the first answer. Only an asynchronous
     * ([AskUserDeliveryMode.SteerTurn]) question records a continuation control in the outbox.
     *
     * @throws AskUserEntryNotFound if [askId] does not exist in the current generation.
     * @throws AskUserAlreadyAnswered if [askId] has already been answered.
     */
    public suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse)

    /** Queues a fired schedule trigger unless the target is a completed subagent. */
    public suspend fun submitScheduleTrigger(agentId: AgentId, scheduleId: Long, description: String)
}
