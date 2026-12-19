package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.auth.AgentInvocationVerifier
import io.github.stream29.kodex.auth.AuthenticatedAgentCaller
import io.github.stream29.kodex.auth.requireLive

import io.github.stream29.kodex.agentsession.contract.AskUserApplicationService
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

internal class BackendAskUserService(
    private val access: AgentAccess,
    private val sessions: SessionApplicationService,
    private val clock: kotlin.time.Clock,
    private val turnStore: TurnStore,
    private val invocations: AgentInvocationVerifier,
    private val onNotification: (Notification) -> Unit,
) : AskUserApplicationService {
    suspend fun createWithRevertClock(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): Pair<AskUserEntry, RevertClock> = createAndNotify(agentId) { storage, epoch ->
        val entry = storage.createAskUser(questions, deliveryMode = deliveryMode, expectedRevertClock = epoch)
        entry to (entry to epoch)
    }

    suspend fun <T> createAndNotify(
        agentId: AgentId,
        create: suspend (MutableKodexAgentStorage, RevertClock) -> Pair<AskUserEntry, T>,
    ): T = mapRevertMismatch {
        val caller = verifiedCaller()
        val record = access.record(agentId)
        if (if (caller == null) record.parentAgentId != null else caller != record.agentId) {
            forbidden("An Agent may only create questions for itself; users may only target a root Agent.")
        }
        val storage = access.mutableStorage(agentId)
        val head = storage.currentHead()
        val (entry, result) = create(storage, head.revertClock)
        if (record.parentAgentId == null && entry.isPending) {
            try {
                onNotification(Notification.AskUserCreated(record.rootAgentId, entry, agentId))
            } catch (failure: Exception) {
                AgentEffectsLogger.warn(failure) { "Could not publish the AskUser notification for Agent $agentId." }
            }
        }
        result
    }

    override suspend fun create(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = createWithRevertClock(agentId, questions, deliveryMode).first

    suspend fun readEntryAtCurrentEpoch(agentId: AgentId, askId: AskId): Pair<AskUserEntry, RevertClock>? =
        mapRevertMismatch {
            val caller = verifiedCaller()
            val record = access.record(agentId)
            if (caller != null && caller != record.agentId && !record.isAnsweredBy(caller)) {
                forbidden("An Agent can only read its own questions and questions from its direct children.")
            }
            val (entries, epoch) = readEntries(agentId)
            entries.firstOrNull { it.askId == askId }?.let { it to epoch }
        }

    private suspend fun readEntries(agentId: AgentId): Pair<List<AskUserEntry>, RevertClock> =
        sessions.withAgentReadSnapshot(agentId) {
            val head = storage.currentHead()
            storage.readEntriesThrough(head.headIndex, head.revertClock) to head.revertClock
        } ?: throw AgentNotFound()

    private suspend fun KodexAgentStorage.readEntriesThrough(headIndex: Int, epoch: RevertClock): List<AskUserEntry> {
        val snapshot = getLastCommitsIn(
            0..headIndex,
            AgentCommitType.AskUserTypes,
            limit = 1,
            expectedRevertClock = epoch,
        ).lastOrNull()?.commit as? AskUserSnapshot
        return snapshot?.entries.orEmpty()
    }

    suspend fun list(agentId: AgentId?): List<BackendAskReceipt> = mapRevertMismatch {
        val caller = verifiedCaller()
        if (agentId != null) {
            val record = access.record(agentId)
            val ownHistory = caller != null && caller == record.agentId
            if (!ownHistory && !record.isAnsweredBy(caller)) {
                forbidden("The question list is only available to the asking Agent or its designated answerer.")
            }
            listEntries(agentId, pendingOnly = !ownHistory)
        } else {
            val parent = caller ?: throw AgentOperationRejected(
                BusinessErrorCode.INVALID_REQUEST, "Specify a root Agent with --agent.",
            )
            val children = sessions.withAgentReadSnapshot(parent) {
                readNeighborhood(parent, includeChildren = true, activeAgentIds = emptySet())?.children
            } ?: throw AgentNotFound()
            children.filter { it.hasPendingAsk && it.identity.isAnsweredBy(parent) }.flatMap {
                val child = it.identity.agentId
                // The Session can be deleted after the neighborhood read.
                try {
                    listEntries(child, pendingOnly = true)
                } catch (_: AgentNotFound) {
                    emptyList()
                }
            }
        }
    }

    private suspend fun listEntries(agentId: AgentId, pendingOnly: Boolean): List<BackendAskReceipt> {
        val (entries, epoch) = readEntries(agentId)
        return entries.mapNotNull { entry ->
            if (!pendingOnly || entry.isPending) BackendAskReceipt(agentId, entry, epoch) else null
        }
    }

    private suspend fun verifiedCaller(): AgentId? = currentCoroutineContext()[AuthenticatedAgentCaller]?.let {
        invocations.requireLive(it.agentId, it.invocationId)
        access.record(it.agentId).agentId
    }

    private fun StoredAgent.isAnsweredBy(caller: AgentId?): Boolean = parentAgentId == caller

    private fun forbidden(message: String): Nothing = throw AgentOperationRejected(BusinessErrorCode.FORBIDDEN, message)

    override suspend fun answer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = mapRevertMismatch {
        val caller = verifiedCaller()
        if (!access.record(agentId).isAnsweredBy(caller)) {
            forbidden("Only the user may answer a root Agent, and only the direct parent may answer a subagent.")
        }
        val storage = access.mutableStorage(agentId)
        val answered = try {
            storage.answerAskUser(askId, response, clock.now(), expectedRevertClock = expectedRevertClock)
        } catch (_: AskUserEntryNotFound) {
            throw AskAnswerRejected(alreadyAnswered = false)
        } catch (_: AskUserAlreadyAnswered) {
            throw AskAnswerRejected(alreadyAnswered = true)
        } catch (cancelled: AskUserAlreadyCancelled) {
            throw AskAnswerRejected(alreadyAnswered = false, alreadyCancelled = true).apply { initCause(cancelled) }
        }
        turnStore.publishDurableHead(agentId, storage)
        answered
    }

    suspend fun cancel(
        agentId: AgentId,
        askId: AskId,
        reason: AskUserCancellationReason,
        expectedRevertClock: RevertClock,
    ): AskUserEntry? {
        val storage = access.mutableStorage(agentId)
        return withContext(NonCancellable) {
            mapRevertMismatch {
                storage.cancelAskUser(askId, reason, expectedRevertClock = expectedRevertClock)
                    ?.also { turnStore.publishDurableHead(agentId, storage) }
            }
        }
    }

    suspend fun submitAnswer(
        agentId: AgentId,
        askId: AskId,
        request: BusinessRequests.SubmitAnswer,
    ): AskUserEntry = answer(agentId, askId, request.response, request.expectedEpoch)
}
