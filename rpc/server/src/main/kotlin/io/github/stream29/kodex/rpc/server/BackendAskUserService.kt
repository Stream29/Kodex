package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentsession.contract.AskUserApplicationService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserDisabledException
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal class BackendAskUserService(
    private val access: AgentAccess,
    private val transaction: AskUserAnswerTransaction,
    private val turnStore: TurnStore,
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
        val record = access.record(agentId)
        val storage = access.mutableStorage(agentId)
        val head = storage.currentHead()
        val (entry, result) = try {
            create(storage, head.revertClock)
        } catch (disabled: AskUserDisabledException) {
            throw AgentAskDisabled(disabled.message ?: "Asking the user is disabled for this Agent.").apply {
                initCause(disabled)
            }
        }
        try {
            onNotification(Notification.AskUserCreated(record.rootAgentId, entry, agentId))
        } catch (failure: Exception) {
            AgentEffectsLogger.warn(failure) { "Could not publish the AskUser notification for Agent $agentId." }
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
            val storage = access.storage(agentId)
            val head = storage.currentHead()
            val snapshot = storage.getLastCommitsIn(
                0..head.headIndex,
                AgentCommitType.AskUserTypes,
                limit = 1,
                expectedRevertClock = head.revertClock,
            ).lastOrNull()?.commit as? AskUserSnapshot
            val entry = snapshot?.entries?.firstOrNull { it.askId == askId } ?: return@mapRevertMismatch null
            entry to head.revertClock
        }

    suspend fun readEntryAtEpoch(
        agentId: AgentId,
        askId: AskId,
        expectedRevertClock: RevertClock,
    ): AskUserEntry? = mapRevertMismatch {
        val storage = access.storage(agentId)
        val snapshot = storage.getLastCommitsIn(
            0..Int.MAX_VALUE,
            AgentCommitType.AskUserTypes,
            limit = 1,
            expectedRevertClock = expectedRevertClock,
        ).lastOrNull()?.commit as? AskUserSnapshot
        snapshot?.entries?.firstOrNull { it.askId == askId }
    }

    override suspend fun answer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = mapRevertMismatch {
        val storage = access.storage(agentId)
        val answered = try {
            transaction.answer(storage, askId, response, expectedRevertClock)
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
