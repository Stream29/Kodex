package io.github.stream29.kodex.agentsession

import kotlinx.coroutines.flow.*

import io.github.stream29.kodex.agentsession.contract.AskUserApplicationService
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserUnavailable
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

public data class BackendAskReceipt(
    public val agentId: AgentId,
    public val entry: AskUserEntry,
    public val epoch: RevertClock,
)

/** The transactional event store enqueues its own heads. Local stores have no repository callback. */
internal suspend fun TimelineHeadBus.notifyLocalWrite(
    agentId: AgentId,
    storage: MutableKodexAgentStorage,
    previous: TimelineHead? = null,
) {
    if (storage is DynamicEventAgentStorage) return
    if (previous == null || storage.currentHead() != previous) publishDurableHead(agentId, storage)
}

public class AskOperations(
    private val sessions: SessionApplicationService,
    private val headBus: TimelineHeadBus,
    private val invocations: InvocationVerifierPort,
    private val callerContext: CallerContextPort = CallerContextPort { null },
    private val clock: Clock = Clock.System,
    checkAdmission: () -> Unit = {},
    private val onNotification: (Notification) -> Unit = {},
) : AskUserApplicationService {
    private val access = AgentAccess(sessions, checkAdmission)

    public suspend fun createAskUserWithRevertClock(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
    ): Pair<AskUserEntry, RevertClock> = createAskUserAndNotify(agentId) { storage, epoch ->
        val entry = storage.createAskUser(arguments, deliveryMode = deliveryMode, expectedRevertClock = epoch)
        entry to (entry to epoch)
    }

    /** Keep admission, epoch fencing and post-commit notification common to both creation transactions. */
    public suspend fun <T> createAskUserAndNotify(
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
        headBus.notifyLocalWrite(agentId, storage, head)
        if (record.parentAgentId == null && entry.isPending) {
            try {
                onNotification(Notification.AskUserCreated(record.rootAgentId, entry, agentId))
            } catch (failure: Exception) {
                AgentEffectsLogger.warn(failure) { "Could not publish the AskUser notification for Agent $agentId." }
            }
        }
        result
    }

    public override suspend fun create(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = createAskUserWithRevertClock(agentId, questions, deliveryMode).first

    public suspend fun readAskUserAtCurrentEpoch(agentId: AgentId, askId: AskId): Pair<AskUserEntry, RevertClock>? =
        mapRevertMismatch {
            val caller = verifiedCaller()
            val record = access.record(agentId)
            if (caller != null && caller != record.agentId && !record.isAnsweredBy(caller)) {
                forbidden("An Agent can only read its own questions and questions from its direct children.")
            }
            val (entries, epoch) = readEntries(agentId)
            entries.firstOrNull { it.askId == askId }?.let { it to epoch }
        }

    /** A settled question can survive a revert; observe the epoch in which it actually resolved. */
    public suspend fun awaitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        epoch: RevertClock,
        reconcileInterval: Duration = 30.seconds,
    ): AskUserEntry {
        suspend fun current(): AskUserEntry? {
            val (entries, clock) = readEntries(agentId)
            if (clock != epoch) unavailable()
            return (entries.firstOrNull { it.askId == askId } ?: unavailable()).takeUnless { it.isPending }
        }
        val (_, currentEpoch) = readAskUserAtCurrentEpoch(agentId, askId) ?: unavailable()
        if (currentEpoch != epoch) unavailable()
        return headBus.headInvalidations(agentId)
            .withPeriodicReconcile(reconcileInterval)
            .mapNotNull { current() }
            .first()
    }

    private fun unavailable(): Nothing =
        throw AgentOperationRejected(BusinessErrorCode.ASK_UNAVAILABLE, "Question unavailable.")

    public suspend fun listAskUsers(agentId: AgentId?): List<BackendAskReceipt> = mapRevertMismatch {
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

    public override suspend fun answer(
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
        } catch (_: AskUserUnavailable) {
            unavailable()
        } catch (_: AskUserAlreadyAnswered) {
            throw AgentOperationRejected(BusinessErrorCode.ASK_ALREADY_ANSWERED, "Question already answered.")
        }
        headBus.notifyLocalWrite(agentId, storage)
        answered
    }

    public suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        expectedEpoch: RevertClock,
        response: RequestUserInputResponse,
    ): AskUserEntry = answer(agentId, askId, response, expectedEpoch)

    public suspend fun disconnectSynchronousAsk(agentId: AgentId, askId: AskId, epoch: RevertClock) {
        withContext(NonCancellable) {
            val storage = access.mutableStorage(agentId)
            val snapshot = storage.currentHead()
            if (snapshot.revertClock == epoch && storage.readEntriesThrough(snapshot.headIndex, epoch).any {
                    it.askId == askId && it.deliveryMode == AskUserDeliveryMode.SynchronousCli && it.isPending
                } && storage.removePendingAskUser(askId, epoch, clock.now())) {
                headBus.notifyLocalWrite(agentId, storage)
            }
        }
    }

    private suspend fun readEntries(agentId: AgentId): Pair<List<AskUserEntry>, RevertClock> =
        sessions.withAgentReadSnapshot(agentId) {
            val head = storage.currentHead()
            storage.readEntriesThrough(head.headIndex, head.revertClock) to head.revertClock
        } ?: throw AgentNotFound()

    private suspend fun KodexAgentStorage.readEntriesThrough(headIndex: Long, epoch: RevertClock): List<AskUserEntry> {
        val snapshot = getLastCommitsIn(
            1L..headIndex,
            setOf(CommitType.SnapshotAskUser),
            limit = 1,
            expectedRevertClock = epoch,
        ).lastOrNull()?.commit as? AskUserSnapshot
        return snapshot?.entries.orEmpty()
    }

    private suspend fun listEntries(agentId: AgentId, pendingOnly: Boolean): List<BackendAskReceipt> {
        val (entries, epoch) = readEntries(agentId)
        return entries.mapNotNull { entry ->
            if (!pendingOnly || entry.isPending) BackendAskReceipt(agentId, entry, epoch) else null
        }
    }

    private suspend fun verifiedCaller(): AgentId? = callerContext.currentCaller()?.let {
        invocations.requireLive(it.agentId, it.invocationId)
        access.record(it.agentId).agentId
    }

    private fun StoredAgent.isAnsweredBy(caller: AgentId?): Boolean = parentAgentId == caller

    private fun forbidden(message: String): Nothing =
        throw AgentOperationRejected(BusinessErrorCode.FORBIDDEN, message)
}
