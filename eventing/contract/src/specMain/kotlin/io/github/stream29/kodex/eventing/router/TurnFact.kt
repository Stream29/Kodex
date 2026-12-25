package io.github.stream29.kodex.eventing.router

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnError

/** Live facts from the writing replica. Consumers must recheck the history generation before delivery. */
public sealed interface TurnFact {
    public val agentId: AgentId
    public val revertClock: RevertClock

    public data class AskCreated(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        public val askId: AskId,
    ) : TurnFact

    public data class TurnCompleted(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        public val commitIndex: Long,
        public val message: AssistantMessage.Final,
    ) : TurnFact

    public data class TurnFailed(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        public val error: TurnError,
    ) : TurnFact
}
