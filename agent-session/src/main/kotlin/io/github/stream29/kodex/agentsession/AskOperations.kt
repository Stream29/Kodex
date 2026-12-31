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
import io.github.stream29.kodex.agentstorage.contract.AgentAccessReviewer
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserCreation
import io.github.stream29.kodex.agentstorage.contract.AskUserUnavailable
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.identity.AgentAction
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
    reviewer: AgentAccessReviewer,
    private val onRootAskCreated: (BackendAskReceipt) -> Unit = {},
) : AskUserApplicationService {
    private val access = AgentAccess(sessions, checkAdmission, reviewer)

    public suspend fun createAskUserWithRevertClock(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
    ): Pair<AskUserEntry, RevertClock> {
        val creation = createQuestion(agentId, arguments, deliveryMode)
        return creation.entry to creation.revertClock
    }

    /** Verifies AskUser creation authority before evaluating any remote file input. */
    public suspend fun requireCanCreate(agentId: AgentId) {
        val caller = verifiedCaller()
        val record = access.record(agentId, AgentAction.Ask)
        if (if (caller == null) record.parentAgentId != null else caller != record.agentId) {
            forbidden("An Agent may only create questions for itself; users may only target a root Agent.")
        }
    }

    /** Verifies AskUser answer authority before evaluating any remote file input. */
    public suspend fun requireCanAnswer(agentId: AgentId) {
        val caller = verifiedCaller()
        val record = access.record(agentId, AgentAction.Ask)
        if (!record.isAnsweredBy(caller)) {
            forbidden("Only the user may answer a root Agent, and only the direct parent may answer a subagent.")
        }
    }

    /** Only the creator receives this local handle. No address can be supplied at disconnect. */
    public class SynchronousAsk internal constructor(
        public val askId: AskId,
        public val revertClock: RevertClock,
        public val disconnect: suspend () -> Unit,
    )

    public suspend fun createSynchronousAsk(agentId: AgentId, arguments: RequestUserInputArgs): SynchronousAsk {
        val creation = createQuestion(agentId, arguments, AskUserDeliveryMode.SynchronousCli)
        check(creation.created && creation.entry.isPending && creation.entry.deliveryMode == AskUserDeliveryMode.SynchronousCli)
        val withdraw = checkNotNull(creation.withdrawPending)
        return SynchronousAsk(creation.entry.askId, creation.revertClock) {
            withContext(NonCancellable) {
                try {
                    withdraw(clock.now())
                } catch (_: RevertClockMismatchException) {
                    // A revert has retired this receipt.
                } catch (_: NoSuchElementException) {
                    // The Agent or its owner is no longer active.
                }
            }
        }
    }

    private suspend fun createQuestion(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserCreation {
        val caller = verifiedCaller()
        return access.asOwner(agentId, AgentAction.Ask) {
            createAsOwner(agentId, caller, arguments, deliveryMode)
        }
    }

    private suspend fun createAsOwner(
        agentId: AgentId,
        caller: AgentId?,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserCreation {
        val record = sessions.getAgentRecord(agentId) ?: throw AgentNotFound()
        if (if (caller == null) record.parentAgentId != null else caller != record.agentId) {
            forbidden("An Agent may only create questions for itself; users may only target a root Agent.")
        }
        val storage = sessions.mutableStorage(agentId)
        recheckAgentCaller()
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
        if (!creation.created || deliveryMode != AskUserDeliveryMode.SynchronousCli || creation.withdrawPending != null) {
            return creation
        }
        // Local stores use the same fixed receipt and need an explicit head publication.
        return creation.copy(withdrawPending = { at ->
            val removed = storage.removePendingAskUser(entry.askId, revertClock, at)
            if (removed) headBus.notifyLocalWrite(agentId, storage)
            removed
        })
    }

    public override suspend fun create(
        agentId: AgentId,
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = createAskUserWithRevertClock(agentId, questions, deliveryMode).first

    public suspend fun readAskUserAtCurrentRevertClock(agentId: AgentId, askId: AskId): Pair<AskUserEntry, RevertClock>? =
        mapRevertMismatch {
            val caller = verifiedCaller()
            val record = access.record(agentId, AgentAction.Ask)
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
        val answer = if (!initialEntry.isPending) initialEntry else headBus.headInvalidations(agentId)
            .withPeriodicReconcile()
            .mapNotNull {
                recheckAgentCaller()
                val (entry, currentRevertClock) = readAskUserAtCurrentRevertClock(agentId, askId) ?: unavailable()
                if (currentRevertClock != revertClock) unavailable()
                entry.takeUnless { it.isPending }
            }
            .first()
        // A retained answer is also a delivery; do not trust the authorization of the creator.
        recheckAgentCaller()
        access.require(agentId, AgentAction.Ask)
        return answer
    }

    private fun unavailable(): Nothing =
        throw AgentOperationRejected(SessionRejectionReason.ASK_UNAVAILABLE, "Question unavailable.")

    public suspend fun listAskUsers(agentId: AgentId?): List<BackendAskReceipt> = mapRevertMismatch {
        val caller = verifiedCaller()
        if (agentId != null) {
            val record = access.record(agentId, AgentAction.Ask)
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
        val decision = access.require(agentId, AgentAction.Ask)
        val record = sessions.getAgentRecord(agentId) ?: throw AgentNotFound()
        if (!record.isAnsweredBy(caller)) {
            forbidden("Only the user may answer a root Agent, and only the direct parent may answer a subagent.")
        }
        decision.asOwner {
            val storage = sessions.mutableStorage(agentId)
            recheckAgentCaller()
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
        access.require(it.agentId, AgentAction.Personal)
        invocations.requireLive(it.agentId, it.invocationId)
        it.agentId
    }

    private fun StoredAgent.isAnsweredBy(caller: AgentId?): Boolean = parentAgentId == caller

    private fun forbidden(message: String): Nothing =
        throw AgentOperationRejected(SessionRejectionReason.FORBIDDEN, message)
}
