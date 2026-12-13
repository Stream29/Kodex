package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef

/** Reads from durable sources without opening a session, attaching ACP or renewing residency. */
public interface AgentReadService {
    public suspend fun getAgentRecord(agentId: AgentId): StoredAgent?
    public suspend fun getAgentCwd(agentId: AgentId): AgentCwd?
    public suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage?
}

/** Result of a committed child completion transaction. */
public data class ChildCompletionResult(
    public val transitioned: Boolean,
    public val askUsersCancelled: Boolean,
)

public data class AgentCompletionResult(
    public val outcome: AgentCompletionOutcome,
    public val transitioned: Boolean,
    public val askUsersCancelled: Boolean,
)

/** Entity operations return durable results, not Turn queue admission. */
public interface SessionApplicationService : AgentReadService {
    public suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry
    public suspend fun listEntries(includeArchived: Boolean = true): List<KodexSessionEntry>
    public suspend fun create(cwd: AgentCwd, providerConfig: AgentProviderConfig): AgentId
    public suspend fun delete(rootAgentId: AgentId)

    /** Returns the persisted root title, or `null` if it is absent or blank. */
    public suspend fun getSessionName(rootAgentId: AgentId): String?

    /** Sets the title of an existing root Session and publishes a catalog change. */
    public suspend fun renameSession(rootAgentId: AgentId, name: String)

    /** Names a root only if still unnamed, returning `false` when absent or already named. */
    public suspend fun compareAndSetDefaultSessionName(rootAgentId: AgentId, name: String): Boolean

    /** Persists the child identity, parent anchor and initial wakeup obligation before returning. */
    public suspend fun spawnSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): StoredAgent

    /**
     * Completes a child (including its parent notification obligation) or archives a root.
     * [callerTerminalId] is present only when the target Agent's own terminal made the request.
     */
    public suspend fun completeAgent(
        agentId: AgentId,
        outcome: AgentCompletionOutcome,
        reason: String?,
        callerTerminalId: EnvironmentTerminalRef? = null,
    ): AgentCompletionResult

    public suspend fun reopenAgent(agentId: AgentId): Boolean

    public suspend fun completeAgent(agentId: AgentId): StoredAgent {
        completeAgent(agentId, AgentCompletionOutcome.Success, null)
        return checkNotNull(getAgentRecord(agentId))
    }

    /**
     * Marks a child completed, atomically settles its pending AskUsers and timeout obligations,
     * and notifies an incomplete direct parent only on transition. Missing Agents and roots are no-ops.
     * Publish a changed AskUser head only after this returns.
     */
    public suspend fun markChildCompleted(agentId: AgentId): ChildCompletionResult {
        if (getAgentRecord(agentId)?.parentAgentId == null) return ChildCompletionResult(false, false)
        val result = completeAgent(agentId, AgentCompletionOutcome.Success, null)
        return ChildCompletionResult(result.transitioned, result.askUsersCancelled)
    }

    /** Clears the completion marker only on a completed child and reports whether it changed. */
    public suspend fun reopenChildIfCompleted(agentId: AgentId): Boolean =
        getAgentRecord(agentId)?.parentAgentId != null && reopenAgent(agentId)

    /**
     * Copies the exact source as an independent root. A null boundary uses the current head,
     * otherwise [untilExclusive] excludes that index. A running or stale source is rejected
     * without creating an Agent. Continuation and live wait identities are not inherited.
     */
    public suspend fun createAgentFork(
        sourceAgentId: AgentId,
        untilExclusive: Int?,
        expectedRevertClock: RevertClock? = null,
    ): AgentForkCopy?
}

/** Validates the caller and Agent, then admits controls without opening a session. */
public interface TurnApplicationService {
    public suspend fun enqueue(agentId: AgentId, control: TurnControl): ControlAdmission

    /** Cancellation bypasses the queue and preserves commands that have not been claimed. */
    public suspend fun stop(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult
}

/** Parallel A-track operations. No active Turn or resident session is required. */
public interface AskUserApplicationService {
    public suspend fun create(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry

    /** Atomically writes the answer, event and (only for SteerTurn) the wakeup obligation. */
    public suspend fun answer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse): AskUserEntry
}
