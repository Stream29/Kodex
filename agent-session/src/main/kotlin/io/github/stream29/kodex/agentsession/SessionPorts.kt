package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision.Allowed
import io.github.stream29.kodex.agentstorage.contract.AgentAccessReviewer
import io.github.stream29.kodex.agentstorage.contract.AgentCallerVerifier
import io.github.stream29.kodex.agentstorage.contract.AgentWriteDenied
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.originalAgentCallerElement
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/** Verified Agent invocation identity supplied by the transport/authentication boundary. */
public data class AuthenticatedCaller(
    public val agentId: AgentId,
    public val invocationId: String,
)

/** Checks a process invocation against the authority that issued it, not an Agent history ID. */
public fun interface InvocationVerifierPort {
    public suspend fun isLive(agentId: AgentId, invocationId: String): Boolean
}

/** Supplies the authenticated Agent caller (if any) from the current execution context. */
public fun interface CallerContextPort {
    public suspend fun currentCaller(): AuthenticatedCaller?
}

/** Validates and canonicalizes a target directory on a connected environment. */
public fun interface CwdValidatorPort {
    public suspend fun validate(environmentId: String, query: DirectoryQuery): DirectoryValidationResult?
}

/** Read-only lookup of a persisted ACP client profile for Agent creation and binding checks. */
public fun interface AcpClientConfigLookup {
    public suspend fun getClientConfig(id: String): AcpClientConfig?
}

/** Read side of the cloud streaming store. It owns flow identity, retention, and cursor validation. */
public fun interface StreamingContentReader {
    public fun follow(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame>
}

/** Adapts a [TurnStore] as a [TimelineHeadBus] when no separate bus instance is supplied. */
public fun TurnStore.asTimelineHeadBus(): TimelineHeadBus =
    (this as? TimelineHeadBus) ?: object : TimelineHeadBus {
        override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
            this@asTimelineHeadBus.publishHead(agentId, head)
        }

        override fun subscribeHead(agentId: AgentId): Flow<TimelineHead> =
            this@asTimelineHeadBus.subscribeHead(agentId)

        override fun headInvalidations(agentId: AgentId): Flow<Unit> =
            this@asTimelineHeadBus.headInvalidations(agentId)
    }

internal class AgentAccess(
    private val agents: AgentReadService,
    private val checkAdmission: () -> Unit,
    private val reviewer: AgentAccessReviewer,
) {
    fun caller(): UserContext {
        checkAdmission()
        return originalAgentCaller()
    }

    suspend fun review(agentId: AgentId, action: AgentAction): Allowed? {
        checkAdmission()
        return reviewer.review(agentId, action) as? Allowed
    }

    suspend fun require(agentId: AgentId, action: AgentAction): Allowed =
        review(agentId, action) ?: throw AgentNotFound()

    suspend fun <T> asOwner(agentId: AgentId, action: AgentAction, block: suspend () -> T): T =
        require(agentId, action).asOwner(block)

    suspend fun requireStreamOwner(agentId: AgentId) {
        require(agentId, AgentAction.Personal)
    }

    suspend fun record(agentId: AgentId, action: AgentAction): StoredAgent {
        require(agentId, action)
        return agents.getAgentRecord(agentId) ?: throw AgentNotFound()
    }

    suspend fun storage(agentId: AgentId, action: AgentAction): KodexAgentStorage {
        require(agentId, action)
        return agents.getAgentStorage(agentId) ?: throw AgentNotFound()
    }
}

internal suspend fun <T> Allowed.asOwner(block: suspend () -> T): T = try {
    withContext(originalAgentCallerElement(caller) + userContextElement(owner)) { block() }
} catch (denied: AgentWriteDenied) {
    throw AgentNotFound(denied)
}

internal suspend fun recheckAgentCaller() {
    currentCoroutineContext()[AgentCallerVerifier]?.verify?.invoke()
}

internal suspend fun AgentReadService.mutableStorage(agentId: AgentId): MutableKodexAgentStorage {
    val storage = getAgentStorage(agentId) ?: throw AgentNotFound()
    return checkNotNull(storage as? MutableKodexAgentStorage) { "Agent $agentId storage is read-only." }
}

internal suspend fun InvocationVerifierPort.requireLive(agentId: AgentId, expected: String?) {
    if (expected != null && !isLive(agentId, expected)) throw AgentNotActive()
}

internal suspend fun StableUserMessage.withVerifiedAuthor(
    checkAccess: suspend (AgentId) -> Unit,
    callerContext: CallerContextPort,
    invocations: InvocationVerifierPort,
): StableUserMessage {
    val caller = callerContext.currentCaller() ?: return this
    checkAccess(caller.agentId)
    invocations.requireLive(caller.agentId, caller.invocationId)
    // The author ID is stable. A display-name lookup would change the FIFO fingerprint on rename.
    return copy(authorAgentId = caller.agentId)
}
