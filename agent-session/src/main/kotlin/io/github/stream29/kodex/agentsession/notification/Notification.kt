package io.github.stream29.kodex.agentsession.notification

import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.eventing.router.TurnFact

/** A notification resolved against the current session history, before channel-specific projection. */
public sealed interface Notification {
    public val rootAgentId: AgentId
    public val agentId: AgentId

    public data class QuestionAsked(
        override val rootAgentId: AgentId,
        public val pendingQuestion: AskUserEntry,
    ) : Notification {
        override val agentId: AgentId get() = rootAgentId
    }

    public data class FinalAnswer(
        override val rootAgentId: AgentId,
        override val agentId: AgentId,
        public val message: AssistantMessage.Final,
    ) : Notification

    public data class TurnFailed(
        override val rootAgentId: AgentId,
        override val agentId: AgentId,
        public val error: TurnError,
    ) : Notification
}

/** Returns null for a deleted agent, discarded history or a question no longer pending on a root. */
public suspend fun resolveNotification(agents: AgentReadService, fact: TurnFact): Notification? {
    val agentId = fact.agentId
    return try {
        val record = agents.getAgentRecord(agentId) ?: return null
        if (fact is TurnFact.AskCreated && record.parentAgentId != null) return null
        val storage = agents.getAgentStorage(agentId) ?: return null
        val rootId = record.rootAgentId
        when (fact) {
            is TurnFact.AskCreated -> {
                val snapshot = storage.getLastCommitsIn(
                    1L..Long.MAX_VALUE,
                    setOf(CommitType.SnapshotAskUser),
                    limit = 1,
                    expectedRevertClock = fact.revertClock,
                ).lastOrNull()?.commit as? AskUserSnapshot ?: return null
                val entry = snapshot.entries.firstOrNull { it.askId == fact.askId && it.isPending } ?: return null
                Notification.QuestionAsked(rootId, entry)
            }
            is TurnFact.TurnCompleted -> {
                if (storage.currentHead().revertClock != fact.revertClock) return null
                Notification.FinalAnswer(rootId, agentId, fact.message)
            }
            is TurnFact.TurnFailed -> {
                if (storage.currentHead().revertClock != fact.revertClock) return null
                Notification.TurnFailed(rootId, agentId, fact.error)
            }
        }
    } catch (_: RevertClockMismatchException) {
        null
    }
}
