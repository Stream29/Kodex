package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentsession.contract.AskUserApplicationService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.AgentAlreadyCompletedException
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentCompleted
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext

internal class BackendAskUserService(
    private val access: AgentAccess,
    private val transaction: AskUserAnswerTransaction,
    private val turnStore: TurnStore,
    private val onNotification: (Notification) -> Unit,
) : AskUserApplicationService {
    override suspend fun create(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = mapRevertMismatch {
        val record = access.incomplete(agentId)
        val storage = access.mutableStorage(agentId)
        val head = storage.currentHead()
        val settings = storage.getLastCommitsIn(
            0..head.headIndex, AgentCommitType.SettingsTypes, limit = 1, expectedRevertClock = head.revertClock,
        ).lastOrNull()?.commit as? KodexAgentSettings
        if (settings?.requestUserInputMode != RequestUserInputMode.AskUser) {
            throw AgentAskDisabled("Asking the user is disabled for this Agent.")
        }
        val entry = try {
            storage.createAskUser(questions, deliveryMode = deliveryMode, expectedRevertClock = head.revertClock)
        } catch (_: AgentAlreadyCompletedException) {
            throw AgentCompleted()
        }
        try {
            onNotification(Notification.AskUserCreated(record.rootAgentId, entry, agentId))
        } catch (failure: Exception) {
            AgentEffectsLogger.warn(failure) { "Could not publish the AskUser notification for Agent $agentId." }
        }
        entry
    }

    override suspend fun answer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse): AskUserEntry {
        val storage = access.storage(agentId)
        val answered = try {
            transaction.answer(storage, askId, response)
        } catch (_: AskUserEntryNotFound) {
            throw AskAnswerRejected(alreadyAnswered = false)
        } catch (_: AskUserAlreadyAnswered) {
            throw AskAnswerRejected(alreadyAnswered = true)
        } catch (cancelled: AskUserAlreadyCancelled) {
            throw AskAnswerRejected(alreadyAnswered = false).apply { initCause(cancelled) }
        }
        turnStore.publishDurableHead(agentId, storage)
        return answered
    }

    suspend fun cancel(agentId: AgentId, askId: AskId, reason: AskUserCancellationReason): AskUserEntry? {
        val storage = access.mutableStorage(agentId)
        return withContext(NonCancellable) {
            storage.cancelAskUser(askId, reason)?.also { turnStore.publishDurableHead(agentId, storage) }
        }
    }

    suspend fun submitAnswer(agentId: AgentId, askId: AskId, request: TurnControlRequests.SubmitAskUserAnswer): TurnControlAccepted {
        require(request.commandId.isNotBlank()) { "Command ID must not be blank." }
        answer(agentId, askId, request.response)
        return TurnControlAccepted(request.commandId)
    }

    suspend fun awaitAnswer(agentId: AgentId, askId: AskId): RequestUserInputResponse {
        val storage = access.storage(agentId)
        // The published head is a signal, not a read boundary. Its subscription replays the
        // latest publication, including a write that races the initial durable check.
        return turnStore.subscribeHead(agentId)
            .map { Unit }
            .onStart { emit(Unit) }
            .mapNotNull {
                val entry = storage.getAskUsersAt(Int.MAX_VALUE).firstOrNull { it.askId == askId }
                    ?: throw AskAnswerRejected(alreadyAnswered = false)
                if (entry.cancelled != null) {
                    throw AskAnswerRejected(alreadyAnswered = false).apply { initCause(AskUserAlreadyCancelled(askId)) }
                }
                entry.answer?.response
            }
            .first()
    }
}
