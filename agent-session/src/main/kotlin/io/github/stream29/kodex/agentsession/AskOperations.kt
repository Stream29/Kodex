package io.github.stream29.kodex.agentsession

import kotlinx.coroutines.flow.*

import io.github.stream29.kodex.agentsession.contract.AskUserApplicationService
import io.github.stream29.kodex.agentsession.contract.BackendAskReceipt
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
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.tool.requestuserinput.InvalidAskUserException
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/** The transactional event store enqueues its own heads. Local stores have no repository callback. */
internal suspend fun TimelineHeadBus.notifyLocalWrite(
    agentId: AgentId,
    storage: MutableKodexAgentStorage,
) {
    if (storage is DynamicEventAgentStorage) return
    publishDurableHead(agentId, storage)
}

public class AskOperations(
    private val sessions: SessionApplicationService,
    private val headBus: TimelineHeadBus,
    private val invocations: InvocationVerifierPort,
    private val callerContext: CallerContextPort = CallerContextPort { null },
    private val clock: Clock = Clock.System,
    checkAdmission: () -> Unit = {},
    activeAgentOwner: suspend (AgentId) -> UserContext?,
    private val onRootAskCreated: (BackendAskReceipt) -> Unit = {},
) : AskUserApplicationService {
    private val access = AgentAccess(sessions, checkAdmission, activeAgentOwner)

    public suspend fun createAskUserWithRevertClock(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
    ): Pair<AskUserEntry, RevertClock> {
        val caller = verifiedCaller()
        return access.asOwner(agentId) {
            createQuestion(agentId, caller, arguments, deliveryMode)
        }
    }

    private suspend fun createQuestion(
        agentId: AgentId,
        caller: AgentId?,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): Pair<AskUserEntry, RevertClock> {
        val record = sessions.getAgentRecord(agentId) ?: throw AgentNotFound()
        if (if (caller == null) record.parentAgentId != null else caller != record.agentId) {
            forbidden("An Agent may only create questions for itself; users may only target a root Agent.")
        }
        val storage = sessions.mutableStorage(agentId)
        val creation = try {
            storage.createAskUser(
                questions = arguments,
                timestamp = clock.now(),
                deliveryMode = deliveryMode,
                expectedRevertClock = null,
                source = null,
            )
        } catch (failure: InvalidAskUserException) {
            throw AgentOperationRejected(SessionRejectionReason.INVALID_REQUEST, failure.message ?: "Invalid AskUser payload.")
        }
        headBus.notifyLocalWrite(agentId, storage)
        val entry = creation.entry
        val revertClock = creation.revertClock
        if (creation.created && record.parentAgentId == null && entry.isPending) {
            try {
                onRootAskCreated(BackendAskReceipt(agentId, entry, revertClock))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AgentEffectsLogger.warn(failure) { "Could not publish the AskUser notification for Agent $agentId." }
            }
        }
        return entry to revertClock
    }

    public override suspend fun create(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = createAskUserWithRevertClock(agentId, questions, deliveryMode).first

    public suspend fun readAskUserAtCurrentRevertClock(agentId: AgentId, askId: AskId): Pair<AskUserEntry, RevertClock>? =
        mapRevertMismatch {
            val caller = verifiedCaller()
            val record = access.record(agentId)
            if (caller != null && caller != record.agentId && !record.isAnsweredBy(caller)) {
                forbidden("An Agent can only read its own questions and questions from its direct children.")
            }
            val (entry, revertClock) = readAskEntry(agentId, askId)
            entry?.let { it to revertClock }
        }

    /** Return retained answers immediately; a pending wait must not cross a revert. */
    public suspend fun awaitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        expectedRevertClock: RevertClock? = null,
    ): AskUserEntry {
        val (initialEntry, revertClock) = readAskUserAtCurrentRevertClock(agentId, askId) ?: unavailable()
        if (expectedRevertClock != null && revertClock != expectedRevertClock) unavailable()
        if (!initialEntry.isPending) return initialEntry
        return headBus.headInvalidations(agentId)
            .withPeriodicReconcile()
            .mapNotNull {
                val (entry, currentRevertClock) = readAskEntry(agentId, askId)
                if (currentRevertClock != revertClock) unavailable()
                (entry ?: unavailable()).takeUnless { it.isPending }
            }
            .first()
    }

    private fun unavailable(): Nothing =
        throw AgentOperationRejected(SessionRejectionReason.ASK_UNAVAILABLE, "Question unavailable.")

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
                SessionRejectionReason.INVALID_REQUEST, "Specify a root Agent with --agent.",
            )
            sessions.readPendingChildAsks(parent) ?: throw AgentNotFound()
        }
    }

    public override suspend fun answer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = mapRevertMismatch {
        val caller = verifiedCaller()
        val owner = access.owner(agentId)
        val record = sessions.getAgentRecord(agentId) ?: throw AgentNotFound()
        if (!record.isAnsweredBy(caller)) {
            forbidden("Only the user may answer a root Agent, and only the direct parent may answer a subagent.")
        }
        withContext(userContextElement(owner)) {
            val storage = sessions.mutableStorage(agentId)
            val answered = try {
                storage.answerAskUser(askId, response, clock.now(), expectedRevertClock = expectedRevertClock)
            } catch (_: AskUserUnavailable) {
                unavailable()
            } catch (_: AskUserAlreadyAnswered) {
                throw AgentOperationRejected(SessionRejectionReason.ASK_ALREADY_ANSWERED, "Question already answered.")
            } catch (failure: InvalidAskUserException) {
                throw AgentOperationRejected(SessionRejectionReason.INVALID_REQUEST, failure.message ?: "Invalid AskUser payload.")
            }
            headBus.notifyLocalWrite(agentId, storage)
            answered
        }
    }

    public suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        expectedRevertClock: RevertClock,
        response: RequestUserInputResponse,
    ): AskUserEntry = answer(agentId, askId, response, expectedRevertClock)

    public suspend fun disconnectSynchronousAsk(agentId: AgentId, askId: AskId, revertClock: RevertClock) {
        withContext(NonCancellable) {
            val owner = access.ownerOrNull(agentId) ?: return@withContext
            withContext(userContextElement(owner)) cleanup@{
                val storage = sessions.getAgentStorage(agentId) ?: return@cleanup
                val mutable = checkNotNull(storage as? MutableKodexAgentStorage) {
                    "Agent $agentId storage is read-only."
                }
                val removed = try {
                    mutable.removePendingAskUser(askId, revertClock, clock.now())
                } catch (_: RevertClockMismatchException) {
                    false
                } catch (_: NoSuchElementException) {
                    false
                }
                if (removed) headBus.notifyLocalWrite(agentId, mutable)
            }
        }
    }

    private suspend fun readAskEntry(agentId: AgentId, askId: AskId): Pair<AskUserEntry?, RevertClock> =
        sessions.withAgentReadSnapshot(agentId) {
            val head = storage.currentHead()
            storage.readAskUserAt(askId, head) to head.revertClock
        } ?: throw AgentNotFound()

    private suspend fun readEntries(agentId: AgentId): Pair<List<AskUserEntry>, RevertClock> =
        sessions.withAgentReadSnapshot(agentId) {
            val head = storage.currentHead()
            storage.readEntriesThrough(head.headIndex, head.revertClock) to head.revertClock
        } ?: throw AgentNotFound()

    private suspend fun KodexAgentStorage.readEntriesThrough(headIndex: Long, revertClock: RevertClock): List<AskUserEntry> {
        val snapshot = getLastCommitsIn(
            1L..headIndex,
            setOf(CommitType.SnapshotAskUser),
            limit = 1,
            expectedRevertClock = revertClock,
        ).lastOrNull()?.commit as? AskUserSnapshot
        return snapshot?.entries.orEmpty()
    }

    private suspend fun listEntries(agentId: AgentId, pendingOnly: Boolean): List<BackendAskReceipt> {
        val (entries, revertClock) = readEntries(agentId)
        return entries.mapNotNull { entry ->
            if (!pendingOnly || entry.isPending) BackendAskReceipt(agentId, entry, revertClock) else null
        }
    }

    private suspend fun verifiedCaller(): AgentId? = callerContext.currentCaller()?.let {
        access.owner(it.agentId)
        invocations.requireLive(it.agentId, it.invocationId)
        it.agentId
    }

    private fun StoredAgent.isAnsweredBy(caller: AgentId?): Boolean = parentAgentId == caller

    private fun forbidden(message: String): Nothing =
        throw AgentOperationRejected(SessionRejectionReason.FORBIDDEN, message)
}
