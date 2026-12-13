package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.AskUserWaiterCleanup
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.contract.candidateIndex
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.uuid.Uuid

private val runtimeHostLogger = KotlinLogging.logger {}

/** Source-compatible name for hosts using the original runtime assembly API. */
public typealias TurnStreamPublisher = io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher

internal class ControlsMirror(
    private val store: TurnStore,
    private val agentId: AgentId,
    private val leaseId: TurnLeaseId,
) {
    val snapshots = MutableStateFlow<ControlsSnapshot?>(null)

    private fun merge(snapshot: ControlsSnapshot) {
        snapshots.update { current -> if (current == null || snapshot.version >= current.version) snapshot else current }
    }

    suspend fun refresh(): ControlsSnapshot {
        merge(store.listControlsWithVersion(agentId))
        return checkNotNull(snapshots.value)
    }

    suspend fun observe() {
        store.subscribeControls(agentId).collect { next ->
            val version = snapshots.value?.version
            if (version != null && next.version > version + 1) refresh()
            merge(next)
        }
    }

    fun current(): ControlsSnapshot = checkNotNull(snapshots.value)

    private fun ControlsSnapshot.removeExactOrNull(index: Int, command: TurnControl): ControlsSnapshot? {
        if (index !in commands.indices || commands[index].commandId != command.commandId) return null
        val remaining = commands.toMutableList().apply { removeAt(index) }
        return ControlsSnapshot(version + 1, remaining)
    }

    suspend fun dequeue(snapshot: ControlsSnapshot, command: TurnControl, selection: ControlSelection): Boolean {
        val claimed = store.dequeueHead(agentId, leaseId, ControlClaim(command, snapshot.version, selection))
        if (claimed) {
            val index = snapshot.commands.candidateIndex(selection)
            val next = snapshot.removeExactOrNull(index, command)
            if (next != null) merge(next) else refresh()
        } else {
            refresh()
        }
        return claimed
    }

    suspend fun dequeueFailTurn(snapshot: ControlsSnapshot, command: TurnControl.FailTurn): Boolean {
        val claimed = store.dequeueFailTurn(agentId, leaseId, ControlClaim(command, snapshot.version, ControlSelection.Head))
        if (claimed) {
            val next = snapshot.removeExactOrNull(0, command)
            if (next != null) merge(next) else refresh()
        } else {
            refresh()
        }
        return claimed
    }
}

internal fun isProvablyNoOpControl(
    command: TurnControl,
    revertClock: RevertClock,
    activeAwaitCallIds: Set<String> = emptySet(),
): Boolean {
    if (command.targetEpoch != null && command.targetEpoch != revertClock) return true
    return when (command) {
        is TurnControl.Steer -> command.events.isEmpty()
        is TurnControl.AwaitTimeout -> command.callId !in activeAwaitCallIds
        else -> false
    }
}

internal fun effectivePreemptingHead(
    commands: List<TurnControl>,
    revertClock: RevertClock,
    activeAwaitCallIds: Set<String> = emptySet(),
): TurnControl? = commands.firstOrNull { !isProvablyNoOpControl(it, revertClock, activeAwaitCallIds) }

internal fun isPreemptingControl(command: TurnControl?): Boolean = when (command) {
    is TurnControl.Steer -> command.events.isNotEmpty()
    is TurnControl.ReconfigureExecution -> true
    is TurnControl.Revert -> true
    else -> false
}

internal class TurnOwnershipLost : CancellationException("Turn no longer owns its lease.")
internal class TurnStopRequested : CancellationException("Turn is cancelling.")

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal class RuntimeProviderHost(
    private val mutableStorage: MutableKodexAgentStorage,
    private val store: TurnStore,
    private val agentId: AgentId,
    private val leaseId: TurnLeaseId,
    initial: MainTrackFrontier,
    private val job: Job,
    private val controls: ControlsMirror,
    private val clock: Clock,
    private val streamPublisher: TurnStreamPublisher?,
) : ProviderHost, AskUserWaiterCleanup {
    override val storage: KodexAgentStorage get() = mutableStorage
    private val writes = Mutex()
    @Volatile
    private var revertClock = initial.revertClock
    private var activeOutput: OutputScope? = null
    val turnClock = initial.turnClock

    private suspend fun ownState(): TurnState.Active {
        currentCoroutineContext().ensureActive()
        job.ensureActive()
        val active = ownedLease()
        if (active.phase == TurnPhase.Cancelling) throw TurnStopRequested()
        return active
    }

    private suspend fun ownedLease(): TurnState.Active =
        (store.getTurnState(agentId) as? TurnState.Active)
            ?.takeIf { it.leaseId == leaseId && it.turnClock == turnClock }
            ?: throw TurnOwnershipLost()

    override suspend fun requireActiveTurn() {
        ownState()
    }

    override suspend fun currentFrontier(): MainTrackFrontier = writes.withLock { ownedFrontier() }

    private suspend fun ownedFrontier(cleanup: Boolean = false): MainTrackFrontier {
        if (cleanup) ownedLease() else ownState()
        return mutableStorage.currentMainTrackFrontier().also {
            if (it.revertClock != revertClock) throw RevertClockMismatchException(revertClock, it.revertClock)
            if (it.turnClock != turnClock) throw MainTrackFrontierMismatchException(turnClock, null, it)
        }
    }

    /** Used only after the worker joins. Allows pending settlement, not provider execution. */
    fun pendingCleanupHost(): ProviderHost = object : ProviderHost by this@RuntimeProviderHost {
        override suspend fun requireActiveTurn() {
            ownedLease()
        }

        override suspend fun currentFrontier(): MainTrackFrontier = writes.withLock { ownedFrontier(cleanup = true) }

        override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int = writes.withLock {
            val actual = ownedFrontier(cleanup = true)
            if (expected.revertClock != actual.revertClock) throw RevertClockMismatchException(expected.revertClock, actual.revertClock)
            if (expected != actual) throw MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex, actual)
            mutableStorage.commitIfAt(
                expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits, clock.now(),
            ).also { onCommit(commits) }
        }

        override suspend fun append(
            commits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        ): Int = writes.withLock {
            check(patchSettings == null)
            val current = ownedFrontier(cleanup = true)
            mutableStorage.commitIfAt(current.revertClock, turnClock, current.mainTrackIndex, commits, clock.now())
                .also { onCommit(commits) }
        }

        override suspend fun settlePending(
            pending: PendingRecord,
            completed: AgentCommit.CompletedTool?,
            trailingCommits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        ): Int = settleAt(pending, completed, trailingCommits, patchSettings, cleanup = true)
    }

    override fun observePreemptingControl(): Flow<Unit> =
        controls.snapshots
            .filterNotNull()
            .filter { snapshot -> isPreemptingControl(effectivePreemptingHead(snapshot.commands, revertClock)) }
            .map {}

    override suspend fun hasValidPreemptingControl(): Boolean {
        ownState()
        val snapshot = controls.refresh()
        val frontier = currentFrontier()
        return isPreemptingControl(effectivePreemptingHead(snapshot.commands, frontier.revertClock))
    }

    suspend fun phase(phase: TurnPhase) {
        val active = ownState()
        if (!store.transitionTurnState(agentId, active, active.copy(phase = phase))) {
            ownState()
            throw TurnOwnershipLost()
        }
    }

    override suspend fun <T> withStreamingOutput(
        block: suspend ProviderStreamSink.() -> T,
    ): T {
        val output = OutputScope()
        writes.withLock {
            val current = ownedFrontier()
            check(activeOutput == null) { "A provider output scope is already open." }
            output.open(current)
            activeOutput = output
        }
        try {
            return ProviderStreamSink { event ->
                writes.withLock {
                    val current = ownedFrontier()
                    if (activeOutput !== output) throw TurnOwnershipLost()
                    // ACP commits stable parts before continuing to stream. Only this same
                    // structured output scope may publish the next display generation.
                    val stream = output.stream ?: output.open(current)
                    if ((ownState().phase as? TurnPhase.RequestLlm)?.stream != stream) throw TurnOwnershipLost()
                    streamPublisher?.publish(agentId, stream, output.offset, event)
                    output.offset++
                }
            }.block()
        } finally {
            withContext(NonCancellable) {
                writes.withLock {
                    activeOutput = null
                    output.retire()
                }
            }
        }
    }

    private inner class OutputScope {
        var stream: TurnStream? = null
        var offset = 0L

        suspend fun open(frontier: MainTrackFrontier): TurnStream =
            TurnStream(frontier.revertClock, frontier.turnClock, Uuid.random().toString(), frontier.mainTrackIndex).also {
                phase(TurnPhase.RequestLlm(it))
                stream = it
                offset = 0
            }

        suspend fun retire() {
            val retired = stream ?: return
            stream = null
            val live = store.getTurnState(agentId) as? TurnState.Active
            if (live?.leaseId == leaseId && (live.phase as? TurnPhase.RequestLlm)?.stream == retired) {
                store.transitionTurnState(agentId, live, live.copy(phase = TurnPhase.RequestLlm()))
            }
        }
    }

    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int = writes.withLock {
        val actual = ownedFrontier()
        if (expected.revertClock != actual.revertClock) throw RevertClockMismatchException(expected.revertClock, actual.revertClock)
        if (expected != actual) throw MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex, actual)
        mutableStorage.commitIfAt(
            expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits, clock.now(),
        ).also { onCommit(commits) }
    }

    override suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int = writes.withLock {
        val current = ownedFrontier()
        val timestamp = clock.now()
        val index = when {
            patchSettings != null -> mutableStorage.patchSettingsIfAt(
                current.revertClock, turnClock, commits, timestamp, patchSettings,
            )
            commits.isEmpty() -> null
            else -> mutableStorage.commitIfAt(current.revertClock, turnClock, null, commits, timestamp)
        }
        index?.also { onCommit(commits) } ?: current.mainTrackIndex
    }

    override suspend fun addPending(pending: PendingRecord): Int = writes.withLock {
        val current = ownedFrontier()
        mutableStorage.addPendingIfAt(current.revertClock, turnClock, pending, clock.now())
            .also { publishHead() }
    }

    override suspend fun settlePending(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int = settleAt(pending, completed, trailingCommits, patchSettings, cleanup = false)

    private suspend fun settleAt(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        cleanup: Boolean,
    ): Int =
        writes.withLock {
            val current = ownedFrontier(cleanup)
            mutableStorage.settlePendingIfAt(
                current.revertClock, turnClock, pending, completed, clock.now(), trailingCommits, patchSettings,
            ).also { onCommit(listOfNotNull(completed) + trailingCommits) }
        }

    private suspend fun onCommit(commits: List<AgentCommit>) {
        if (commits.any { it.commitType.track.invalidatesDisplayStream }) {
            try {
                activeOutput?.retire()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                runtimeHostLogger.warn(failure) {
                    "Failed to retire active display stream after durable commit for agent $agentId."
                }
            }
        }
        publishHead()
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int =
        writes.withLock {
            val frontier = ownedFrontier()
            mutableStorage.replacePendingIfAt(frontier.revertClock, turnClock, oldPending, newPending, clock.now())
                .also { publishHead() }
        }

    suspend fun revert(untilExclusive: Int) = writes.withLock {
        val current = ownedFrontier()
        mutableStorage.revertTo(current.revertClock, turnClock, untilExclusive - 1).also {
            revertClock = it.revertClock
        }
    }

    override suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode) =
        writes.withLock {
            val current = ownedFrontier()
            mutableStorage.createAskUser(questions, clock.now(), deliveryMode, current.revertClock).also { publishHead() }
        }

    override suspend fun cancelPendingAskUsers(reason: AskUserCancellationReason) = writes.withLock {
        ownedFrontier(cleanup = true)
        if (mutableStorage.cancelPendingAskUsers(reason, clock.now()).isNotEmpty()) publishHead()
    }

    override suspend fun stillOwnsLease(): Boolean = try {
        ownedLease()
        true
    } catch (_: TurnOwnershipLost) {
        false
    } catch (_: Exception) {
        false
    }

    override suspend fun rollbackAcpContinuationIfPresent(
        externalSessionId: String,
        created: Boolean,
        expectedNextWatermark: Int,
        previousWatermark: Int?,
    ): Boolean = writes.withLock {
        val frontier = ownedFrontier(cleanup = true)
        if (frontier.mainTrackIndex < 0) return@withLock false
        val settings = mutableStorage.getSettingsAtOrNull(frontier.mainTrackIndex) ?: return@withLock false
        val active = mutableStorage.activeAcpContinuationWithIndex(settings, frontier) ?: return@withLock false
        if (active.cursor.externalSessionId != externalSessionId) return@withLock false
        val rollbackCommit: AgentCommit = if (created) {
            StableContinuationInvalid("prompt_not_attempted")
        } else {
            if (active.cursor.lastDispatchedCommitIndex != expectedNextWatermark) return@withLock false
            StableContinuation(
                active.cursor.copy(lastDispatchedCommitIndex = previousWatermark),
                frontier.revertClock.value,
            )
        }
        mutableStorage.commitIfAt(
            frontier.revertClock,
            turnClock,
            frontier.mainTrackIndex,
            listOf(rollbackCommit),
            clock.now(),
        )
        publishHead()
        true
    }

    override suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
    ): Boolean {
        require(reason == "cancel_unfenced") {
            "Unsupported ACP continuation invalidation reason: $reason"
        }
        return writes.withLock {
            val frontier = ownedFrontier(cleanup = true)
            if (frontier.mainTrackIndex < 0) return@withLock false
            val settings = mutableStorage.getSettingsAtOrNull(frontier.mainTrackIndex) ?: return@withLock false
            val active = mutableStorage.activeAcpContinuationWithIndex(settings, frontier) ?: return@withLock false
            if (active.cursor.externalSessionId != externalSessionId) return@withLock false
            mutableStorage.commitIfAt(
                frontier.revertClock,
                turnClock,
                frontier.mainTrackIndex,
                listOf(StableContinuationInvalid(reason)),
                clock.now(),
            )
            publishHead()
            true
        }
    }

    private suspend fun publishHead() {
        try {
            store.publishHead(agentId, mutableStorage.currentHead())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            runtimeHostLogger.warn(failure) {
                "Failed to publish durable head to turn store after commit for agent $agentId."
            }
        }
    }
}
