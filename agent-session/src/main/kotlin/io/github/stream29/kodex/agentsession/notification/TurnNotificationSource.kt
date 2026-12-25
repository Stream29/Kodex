package io.github.stream29.kodex.agentsession.notification

import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.eventing.router.TurnFact
import java.util.concurrent.ConcurrentHashMap

private const val MaxCompletionDedupEntries: Int = 4096

/** Collects completion candidates by lease and publishes them only after successful release. */
public class TurnNotificationSource : TurnNotificationCallbacks, AutoCloseable {
    private val finalMessages = ConcurrentHashMap<Pair<AgentId, TurnLeaseId>, TurnFact.TurnCompleted>()
    private val emittedCompletions = LinkedHashSet<CompletionDedupKey>()

    /** A single non-blocking route for both runtime and externally created root questions. */
    @Volatile
    public var onFact: ((TurnFact) -> Unit)? = null

    override fun onCommitsCommitted(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        commitIndex: Long,
        commits: List<AgentCommit>,
    ) {
        val key = agentId to leaseId
        if (commits.any { it is Snapshot.PendingTools && it.items.isNotEmpty() }) {
            finalMessages.remove(key)
            return
        }
        val effective = commits.filterNot {
            it is CompactionPoint.Repaired || it is CompactionPoint.Pruned || it is CompactionPoint.Handoff
        }
        val position = effective.executionPositionInGroup { it.commitType } ?: return
        val message = when (position) {
            is AssistantMessage.Final -> position
            is Completed.Success -> effective.lastOrNull {
                val type = it.commitType
                !type.isLifecycleDecision && type in CommitType.StateHistoryCommitTypes
            } as? AssistantMessage.Final
            else -> null
        }
        if (message == null) {
            finalMessages.remove(key)
        } else {
            finalMessages[key] = TurnFact.TurnCompleted(agentId, revertClock, commitIndex, message)
        }
    }

    public fun onAskUserCreated(agentId: AgentId, revertClock: RevertClock, askId: AskId) {
        onFact?.invoke(TurnFact.AskCreated(agentId, revertClock, askId))
    }

    override fun onAskUserCreated(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, askId: AskId) {
        onAskUserCreated(agentId, revertClock, askId)
    }

    override fun onTurnFailed(agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) {
        finalMessages.remove(agentId to leaseId)
        if (error.kind == "turn" || error.kind == "stop") {
            onFact?.invoke(TurnFact.TurnFailed(agentId, revertClock, error))
        }
    }

    override fun onTurnReverted(agentId: AgentId, leaseId: TurnLeaseId) {
        finalMessages.remove(agentId to leaseId)
    }

    override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) {
        val pending = finalMessages.remove(agentId to leaseId) ?: return
        val key = CompletionDedupKey(agentId, leaseId, pending.revertClock, pending.commitIndex)
        synchronized(emittedCompletions) {
            if (!emittedCompletions.add(key)) return
            if (emittedCompletions.size > MaxCompletionDedupEntries) {
                emittedCompletions.remove(emittedCompletions.first())
            }
        }
        onFact?.invoke(pending)
    }

    override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) {
        finalMessages.remove(agentId to leaseId)
    }

    override fun close() {
        finalMessages.clear()
        synchronized(emittedCompletions) { emittedCompletions.clear() }
    }

    private data class CompletionDedupKey(
        val agentId: AgentId,
        val leaseId: TurnLeaseId,
        val revertClock: RevertClock,
        val commitIndex: Long,
    )
}
