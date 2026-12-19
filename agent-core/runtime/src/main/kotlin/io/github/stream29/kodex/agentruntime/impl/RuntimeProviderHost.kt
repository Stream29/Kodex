package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublishResult
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentstate.contract.AgentLlmTurnSession
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.AskUserWaiterCleanup
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.BoundPendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.BuiltinAwaitBatchSettlementResult
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TerminalAwaitTransition
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentstate.contract.AcpPreemptDecision
import io.github.stream29.kodex.agentturn.contract.AcpPromptScope
import io.github.stream29.kodex.agentturn.contract.AcpPreemptionInspection
import io.github.stream29.kodex.agentturn.contract.AcpScopeStatus
import io.github.stream29.kodex.agentturn.contract.AcpWinnerClaimResult
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.PeekedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentstorage.contract.PendingClearDecision
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val runtimeHostLogger = KotlinLogging.logger {}
private val inMemoryTerminalRefClocks = ConcurrentHashMap<AgentId, AtomicLong>()
private val inMemoryAwaitIdCounter = AtomicLong(0L)

/** Source-compatible name for hosts using the original runtime assembly API. */
public typealias TurnStreamPublisher = io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher

// A malformed entry is a FIFO barrier until the worker isolates it at the head.
internal val RawControlsSnapshot.commands: List<TurnControl>
    get() = buildList {
        for (entry in entries) add((entry as? QueuedControlEntry.Valid)?.control ?: break)
    }

internal class ControlsMirror(
    private val store: TurnStore,
    private val agentId: AgentId,
    private val leaseId: TurnLeaseId,
) {
    private val snapshots = MutableStateFlow<RawControlsSnapshot?>(null)
    val changes = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    suspend fun refresh(): RawControlsSnapshot {
        val snapshot = store.listRawControlsWithVersion(agentId)
        snapshots.update { current -> if (current == null || snapshot.version >= current.version) snapshot else current }
        return checkNotNull(snapshots.value)
    }

    suspend fun observe() {
        store.subscribeControls(agentId).collect {
            if (it.version != snapshots.value?.version) refresh()
            changes.tryEmit(Unit) // Re-arming a paused wait can wake us without changing Q.
        }
    }

    fun current(): RawControlsSnapshot = checkNotNull(snapshots.value)

    fun currentOrNull(): RawControlsSnapshot? = snapshots.value

    suspend fun dequeueFailTurn(snapshot: RawControlsSnapshot, command: TurnControl.FailTurn): Boolean {
        // Non-destructive verification only: LUA_DEQUEUE_FAIL_TURN does NOT LPOP and does NOT set phase=cancelling.
        val verified = store.dequeueFailTurn(agentId, leaseId, ControlClaim(command, snapshot.version, ControlSelection.Head, snapshot.entries.first().rawToken))
        if (!verified) refresh()
        return verified
    }

    suspend fun peekHead(
        selection: ControlSelection = ControlSelection.Head,
        allowWhileCancelling: Boolean = false,
    ): PeekedControlEntry? = store.peekHeadEntry(agentId, leaseId, selection, allowWhileCancelling)

    suspend fun ackControl(rawToken: String, expectedVersion: Long? = null, expectedIndex: Int? = null): Boolean {
        val acked = store.ackControl(agentId, leaseId, rawToken, expectedVersion, expectedIndex)
        refresh()
        return acked
    }

    suspend fun ackExact(entry: QueuedControlEntry.Valid, version: Long, verifyRetry: suspend () -> Unit) {
        var expectedVersion = version
        var index = entry.index
        repeat(8) {
            if (ackControl(entry.rawToken, expectedVersion, index)) return
            val latest = current() // ackControl refreshed Q even on a CAS miss.
            val match = latest.entries.firstOrNull {
                it is QueuedControlEntry.Valid && it.rawToken == entry.rawToken &&
                    it.control == entry.control && it.sealedScope == entry.sealedScope
            } ?: return
            verifyRetry()
            expectedVersion = latest.version
            index = match.index
        }
        throw RecoverableTurnInterruptionException(
            "Queue kept changing while acknowledging ${entry.control.commandId}; retaining exact wrapper for recovery.",
        )
    }
}

internal fun isProvablyNoOpControl(
    command: TurnControl,
    revertClock: RevertClock,
    activeAwaitCallIds: Set<String> = emptySet(),
    absorbedTerminalRefs: Set<EnvironmentTerminalRef> = emptySet(),
    committedSourceEventIds: Set<String> = emptySet(),
    consumedBuiltinAwaitIds: Set<AwaitId> = emptySet(),
): Boolean {
    if (command.targetEpoch != null && command.targetEpoch != revertClock) return true
    return when (command) {
        is TurnControl.Steer -> command.events.isEmpty() ||
            (command.sourceEventId != null && command.sourceEventId in committedSourceEventIds) ||
            (absorbedTerminalRefs.isNotEmpty() && command.events.all {
                it is StableTerminalExitedEvent && it.terminalId != null && it.terminalId in absorbedTerminalRefs
            })
        is TurnControl.AwaitTimeout -> command.callId !in activeAwaitCallIds
        is TurnControl.BuiltinAwaitEvent -> command.callId !in activeAwaitCallIds && command.awaitId in consumedBuiltinAwaitIds
        else -> false
    }
}

internal fun effectivePreemptingHead(
    commands: List<TurnControl>,
    revertClock: RevertClock,
    activeAwaitCallIds: Set<String> = emptySet(),
    absorbedTerminalRefs: Set<EnvironmentTerminalRef> = emptySet(),
    committedSourceEventIds: Set<String> = emptySet(),
    consumedBuiltinAwaitIds: Set<AwaitId> = emptySet(),
): TurnControl? = commands.firstOrNull {
    !isProvablyNoOpControl(
        command = it,
        revertClock = revertClock,
        activeAwaitCallIds = activeAwaitCallIds,
        absorbedTerminalRefs = absorbedTerminalRefs,
        committedSourceEventIds = committedSourceEventIds,
        consumedBuiltinAwaitIds = consumedBuiltinAwaitIds,
    )
}

internal fun isPreemptingControl(command: TurnControl?): Boolean = when (command) {
    is TurnControl.Steer -> command.events.isNotEmpty()
    is TurnControl.ReconfigureExecution -> true
    is TurnControl.Revert -> true
    else -> false
}

internal suspend fun KodexAgentStorage.hasValidPreemptingHead(
    commands: List<TurnControl>,
    frontier: MainTrackFrontier,
    knownPhase: AgentState? = null,
): Boolean = isPreemptingControl(validHead(commands, frontier, knownPhase))

internal suspend fun KodexAgentStorage.liveSubagentAskSteer(command: TurnControl.Steer): TurnControl.Steer {
    if (command.events.none { it is StableSubagentAskEvent }) return command
    val dynamic = this as? DynamicEventAgentStorage
    return command.copy(events = command.events.filter { event ->
        event !is StableSubagentAskEvent || dynamic?.isPendingSubagentAsk(event) == true
    })
}

private suspend fun KodexAgentStorage.validHead(
    commands: List<TurnControl>,
    frontier: MainTrackFrontier,
    knownPhase: AgentState? = null,
): TurnControl? {
    if (commands.isEmpty()) return null
    val phase = knownPhase ?: if (frontier.mainTrackIndex >= 0) {
        getStateAt(frontier.revertClock, frontier.mainTrackIndex)
    } else {
        AgentState.Empty
    }
    val activeAwaitCallIds = (phase as? AgentState.AwaitPending)?.events?.mapTo(HashSet()) { it.callId } ?: emptySet()
    val candidateTerminalRefs = HashSet<EnvironmentTerminalRef>()
    val candidateSourceEventIds = HashSet<String>()
    val candidateBuiltinAwaitIds = HashSet<AwaitId>()
    val checkedPrefix = ArrayList<TurnControl>()
    for (queued in commands) {
        if (queued.targetEpoch != null && queued.targetEpoch != frontier.revertClock) continue
        val command = if (queued is TurnControl.Steer) liveSubagentAskSteer(queued) else queued
        checkedPrefix += command
        if (command is TurnControl.AwaitTimeout && command.callId !in activeAwaitCallIds) continue
        if (command is TurnControl.BuiltinAwaitEvent) {
            if (command.callId !in activeAwaitCallIds) {
                candidateBuiltinAwaitIds += command.awaitId
                continue
            }
            break
        }
        if (command is TurnControl.Steer && command.events.isEmpty()) continue
        if (command is TurnControl.Steer) {
            var possiblyNoOp = false
            command.sourceEventId?.let {
                candidateSourceEventIds += it
                possiblyNoOp = true
            }
            if (command.events.all { it is StableTerminalExitedEvent && it.terminalId != null }) {
                for (event in command.events) {
                    (event as? StableTerminalExitedEvent)?.terminalId?.let { candidateTerminalRefs += it }
                }
                possiblyNoOp = true
            }
            if (possiblyNoOp) continue
        }
        break
    }
    val absorbedTerminalRefs = if (candidateTerminalRefs.isEmpty()) {
        emptySet()
    } else {
        val head = currentHead()
        if (head.revertClock != frontier.revertClock) {
            throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
        }
        findAbsorbedTerminalRefs(frontier.revertClock, head.headIndex, candidateTerminalRefs)
    }
    val committedSourceEventIds = if (candidateSourceEventIds.isEmpty()) {
        emptySet()
    } else {
        findCommittedSourceEventIds(candidateSourceEventIds)
    }
    val consumedBuiltinAwaitIds = if (candidateBuiltinAwaitIds.isEmpty()) {
        emptySet()
    } else {
        val dynamicStorage = this as? DynamicEventAgentStorage
        if (dynamicStorage == null) {
            // Pure in-memory storage without event_awaits rows: non-pending BuiltinAwaitEvent is safe to treat as no-op.
            candidateBuiltinAwaitIds
        } else {
            val waits = dynamicStorage.inspectManagedWaits(candidateBuiltinAwaitIds)
            candidateBuiltinAwaitIds.filterTo(HashSet()) { awaitId ->
                val snap = waits[awaitId]
                snap == null || snap.consumed
            }
        }
    }
    return effectivePreemptingHead(
            commands = checkedPrefix,
            revertClock = frontier.revertClock,
            activeAwaitCallIds = activeAwaitCallIds,
            absorbedTerminalRefs = absorbedTerminalRefs,
            committedSourceEventIds = committedSourceEventIds,
            consumedBuiltinAwaitIds = consumedBuiltinAwaitIds,
        )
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
    private val streamSink: TurnStreamSink? = streamPublisher as? TurnStreamSink,
    private val turnNotificationCallbacks: TurnNotificationCallbacks? = streamPublisher as? TurnNotificationCallbacks,
) : ProviderHost, AskUserWaiterCleanup {
    override val storage: KodexAgentStorage get() = mutableStorage
    private val writes = Mutex()
    @Volatile
    private var revertClock = initial.revertClock
    private var activeOutput: OutputScope? = null
    @Volatile
    private var currentStream: TurnStream? = null
    @Volatile
    private var commitSource: Pair<String, (AgentCommit) -> Boolean>? = null
    private val turnSessionLock = Any()
    private var activeTurnSession: AgentLlmTurnSession? = null
    private var turnSessionClosed: Boolean = false
    val turnClock = initial.turnClock

    override fun turnSession(factory: () -> AgentLlmTurnSession?): AgentLlmTurnSession? {
        synchronized(turnSessionLock) {
            if (turnSessionClosed) return null
            activeTurnSession?.let { return it }
        }
        val created = factory() ?: return null
        var discard: AgentLlmTurnSession? = null
        val installed = synchronized(turnSessionLock) {
            when {
                turnSessionClosed -> {
                    discard = created
                    null
                }
                activeTurnSession == null -> {
                    activeTurnSession = created
                    created
                }
                else -> {
                    discard = created
                    activeTurnSession
                }
            }
        }
        if (discard != null) {
            runCatching { discard.close() }
        }
        return installed
    }

    override fun resetTurnSession() {
        val current = synchronized(turnSessionLock) { activeTurnSession }
        current?.reset()
    }

    fun closeTurnSession() {
        val current = synchronized(turnSessionLock) {
            turnSessionClosed = true
            val existing = activeTurnSession
            activeTurnSession = null
            existing
        }
        current?.close()
    }

    private suspend fun ownState(): TurnState.Active {
        currentCoroutineContext().ensureActive()
        job.ensureActive()
        val active = ownedLease()
        if (active.phase is TurnPhase.Cancelling) throw TurnStopRequested()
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
        override fun turnSession(factory: () -> AgentLlmTurnSession?): AgentLlmTurnSession? = null

        override suspend fun requireActiveTurn() {
            ownedLease()
        }

        override suspend fun currentFrontier(): MainTrackFrontier = writes.withLock { ownedFrontier(cleanup = true) }

        override suspend fun commit(
            expected: MainTrackFrontier,
            commits: List<AgentCommit>,
            replayThrough: Int?,
        ): Int = commitStrict(expected, commits, replayThrough, cleanup = true)

        override suspend fun append(
            commits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
            pendingDrafts: List<PendingToolDraft>?,
        ): Int = writes.withLock {
            check(patchSettings == null)
            val current = ownedFrontier(cleanup = true)
            mutableStorage.commitIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                mainTrackIndex = current.mainTrackIndex,
                commits = commits,
                timestamp = clock.now(),
                expectedLeaseId = leaseId.value,
                pendingDrafts = pendingDrafts,
            ).also { commitIndex -> onCommit(current.revertClock, commitIndex, commits) }
        }

        override suspend fun settlePending(
            pending: PendingRecord,
            completed: AgentCommit.CompletedTool?,
            trailingCommits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        ): Int = settleAt(pending, completed, trailingCommits, patchSettings, cleanup = true)
    }

    override fun observePreemptingControl(): Flow<Unit> =
        controls.changes.filter { controls.currentOrNull()?.entries?.isNotEmpty() == true }

    internal val acp = AcpWaitLifecycle(mutableStorage, store, agentId, leaseId, clock, controls)

    override suspend fun openAcpPromptScope(
        invocationId: String, attachmentGeneration: Long, expectedEpoch: RevertClock,
    ): AcpPromptScope? = writes.withLock {
        val active = ownState()
        if (active.phase !is TurnPhase.RequestLlm || revertClock != expectedEpoch) return@withLock null
        val snapshot = controls.refresh()
        if (snapshot.entries.any { it is QueuedControlEntry.Corrupted ||
                (it is QueuedControlEntry.Valid && it.control is TurnControl.AcpAwaitEvent) } ||
            mutableStorage.hasValidPreemptingHead(snapshot.commands, ownedFrontier())
        ) return@withLock null
        // phase() and OutputScope always read the current lease before copying it, including the new promptSeq.
        store.openAcpPromptScope(agentId, active, snapshot.version, invocationId, attachmentGeneration, expectedEpoch)
    }

    override suspend fun evaluateAcpPreemption(
        scope: AcpPromptScope, existingWinner: Pair<AwaitId, String>?,
    ): AcpPreemptDecision {
        requireActiveTurn()
        if (existingWinner != null) {
            return if (store.checkAcpWinnerStillValid(agentId, scope, existingWinner.first)) {
                AcpPreemptDecision.AcpAwaitWon(existingWinner.first, existingWinner.second)
            } else AcpPreemptDecision.None
        }
        suspend fun recoverWinner(inspection: AcpPreemptionInspection): AcpPreemptDecision.AcpAwaitWon {
            val id = checkNotNull(inspection.winnerAwaitId)
            val commandId = inspection.winnerCommandId ?: checkNotNull(inspection.controls.entries.firstNotNullOfOrNull {
                val command = (it as? QueuedControlEntry.Valid)?.control as? TurnControl.AcpAwaitEvent
                command?.takeIf { it.awaitId == id && it.matches(scope) }?.commandId
            })
            requireActiveTurn()
            return AcpPreemptDecision.AcpAwaitWon(id, commandId)
        }
        while (true) {
            val inspection = store.inspectControlsAndAcpScope(agentId, scope)
            if (inspection.scopeStatus == AcpScopeStatus.Winner) return recoverWinner(inspection)
            if (inspection.scopeStatus != AcpScopeStatus.Open) return AcpPreemptDecision.None
            val raw = inspection.controls
            val skippedBeforeHead = mutableSetOf<AwaitId>()
            val candidates = buildList {
                for (entry in raw.entries) {
                    if (entry !is QueuedControlEntry.Valid || entry.sealedScope != null) break
                    val command = entry.control
                    if (command is TurnControl.AcpAwaitEvent) {
                        if (!command.matches(scope)) continue
                        if (command.awaitId !in inspection.liveAwaitIds) {
                            skippedBeforeHead.add(command.awaitId)
                            continue
                        }
                        add(command)
                        break // A live wait for this scope cannot be a no-op.
                    }
                    add(command)
                }
            }
            val head = mutableStorage.validHead(candidates, currentFrontier())
            if (head !is TurnControl.AcpAwaitEvent) {
                return if (isPreemptingControl(head)) AcpPreemptDecision.NormalPreempt else AcpPreemptDecision.None
            }
            val entry = raw.entries.first { it is QueuedControlEntry.Valid && it.control === head }
            val claim = try {
                store.tryClaimAcpAwaitWinner(
                    agentId, scope, raw.version, entry.index, entry.rawToken, head.awaitId, head.commandId,
                    skippedPrecedingAwaitIds = skippedBeforeHead,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val reread = store.inspectControlsAndAcpScope(agentId, scope)
                if (reread.scopeStatus != AcpScopeStatus.Winner) throw failure
                return recoverWinner(reread)
            }
            val won = when (claim) {
                is AcpWinnerClaimResult.Won -> claim.awaitId
                is AcpWinnerClaimResult.AlreadyWinner -> claim.awaitId
                is AcpWinnerClaimResult.Rejected -> continue
            }
            if (won == head.awaitId) return AcpPreemptDecision.AcpAwaitWon(won, head.commandId)
        }
    }

    override suspend fun sealAcpPromptScope(scope: AcpPromptScope, winner: Pair<AwaitId, String>?) {
        acp.seal(scope, winner)
    }

    override suspend fun hasValidPreemptingControl(): Boolean {
        ownState()
        val snapshot = controls.refresh()
        val frontier = currentFrontier()
        return mutableStorage.hasValidPreemptingHead(snapshot.commands.filterNot { it is TurnControl.AcpAwaitEvent }, frontier)
    }

    suspend fun phase(phase: TurnPhase) {
        val active = ownState()
        if (!store.transitionTurnState(agentId, active, active.copy(phase = phase))) {
            ownState()
            throw TurnOwnershipLost()
        }
    }

    suspend fun renewActiveStream() {
        val active = currentStream ?: return
        streamSink?.renewStream(agentId, leaseId, active)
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
                if (event is AgentStreamEvent.ToolStatusChanged || event is AgentStreamEvent.UnknownItem) {
                    return@ProviderStreamSink
                }
                writes.withLock {
                    currentCoroutineContext().ensureActive()
                    job.ensureActive()
                    if (activeOutput !== output) throw TurnOwnershipLost()
                    // ACP commits stable parts before continuing to stream. Only this same
                    // structured output scope may publish the next display generation.
                    val stream = output.stream ?: output.open(ownedFrontier())
                    publishStreamEvent(stream, event)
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

    private suspend fun publishStreamEvent(stream: TurnStream, event: AgentStreamEvent) {
        val sink = streamSink
        if (sink != null) {
            when (val result = sink.publish(agentId, leaseId, stream, event)) {
                TurnStreamPublishResult.NoDelta,
                is TurnStreamPublishResult.Appended,
                is TurnStreamPublishResult.DuplicateIdempotent,
                -> Unit
                TurnStreamPublishResult.FencedRejected -> throw TurnOwnershipLost()
                is TurnStreamPublishResult.GapOrConflict -> {
                    runtimeHostLogger.error {
                        "Streaming output gap/conflict for agent $agentId flow ${stream.flowId}: ${result.reason}"
                    }
                    try {
                        store.publishTurnError(
                            agentId,
                            TurnError(leaseId.value, "stream", "STREAM_CONFLICT", result.reason),
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        runtimeHostLogger.warn(failure) {
                            "Failed to report streaming conflict for agent $agentId."
                        }
                    }
                }
                is TurnStreamPublishResult.UnknownTransportFailure -> {
                    runtimeHostLogger.warn(result.cause) {
                        "Streaming output transport failure for agent $agentId flow ${stream.flowId}; frozen batch kept for retry."
                    }
                }
            }
            return
        }
        streamPublisher?.publish(agentId, stream, event)
    }

    private inner class OutputScope {
        var stream: TurnStream? = null

        suspend fun open(frontier: MainTrackFrontier): TurnStream {
            val next = TurnStream(frontier.revertClock, frontier.turnClock, Uuid.random().toString(), frontier.mainTrackIndex)
            streamSink?.openStream(agentId, leaseId, next)
            try {
                phase(TurnPhase.RequestLlm(next))
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    try {
                        streamSink?.closeStream(agentId, leaseId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (closeFailure: Exception) {
                        failure.addSuppressed(closeFailure)
                    }
                }
                throw failure
            }
            stream = next
            currentStream = next
            return next
        }

        suspend fun retire() {
            val retired = stream ?: return
            stream = null
            currentStream = null
            try {
                val live = store.getTurnState(agentId) as? TurnState.Active
                if (live?.leaseId == leaseId && (live.phase as? TurnPhase.RequestLlm)?.stream == retired) {
                    store.transitionTurnState(agentId, live, live.copy(phase = TurnPhase.RequestLlm()))
                }
            } finally {
                withContext(NonCancellable) {
                    try {
                        streamSink?.closeStream(agentId, leaseId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        runtimeHostLogger.warn(failure) {
                            "Failed to close display stream for agent $agentId lease $leaseId."
                        }
                    }
                }
            }
        }
    }

    suspend fun <T> withSteerSourceEventId(sourceEventId: String?, block: suspend () -> T): T {
        if (sourceEventId == null) return block()
        return withCommitSource(sourceEventId, { it is AgentCommit.Steerable }, block)
    }

    suspend fun <T> withControlSource(commandId: String, matches: (AgentCommit) -> Boolean = { it is StableResume }, block: suspend () -> T): T =
        withCommitSource("control:$commandId", matches, block)

    private suspend fun <T> withCommitSource(
        id: String,
        matches: (AgentCommit) -> Boolean,
        block: suspend () -> T,
    ): T {
        val previous = commitSource
        commitSource = id to matches
        return try {
            block()
        } finally {
            commitSource = previous
        }
    }

    override suspend fun commit(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Int?,
    ): Int = commitStrict(expected, commits, replayThrough, cleanup = false)

    override suspend fun commitModelResponse(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        pendingDrafts: List<PendingToolDraft>?,
        replayThrough: Int?,
    ): Int = commitStrict(expected, commits, replayThrough, cleanup = false, pendingDrafts = pendingDrafts, protectCommit = true)

    private suspend fun commitStrict(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Int?,
        cleanup: Boolean,
        pendingDrafts: List<PendingToolDraft>? = null,
        protectCommit: Boolean = false,
    ): Int {
        require(replayThrough == null || !cleanup) {
            "Cleanup host does not permit replay-fenced commits."
        }
        return writes.withLock {
            val actual = ownedFrontier(cleanup)
            if (expected.revertClock != actual.revertClock) {
                throw RevertClockMismatchException(expected.revertClock, actual.revertClock)
            }
            if (expected != actual) {
                throw MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex, actual)
            }
            val sourceEventIds = commitSource?.let { (id, matches) ->
                commits.indexOfFirst(matches).takeIf { it >= 0 }?.let { mapOf(it to id) }
            }.orEmpty()
            suspend fun persist() = mutableStorage.commitIfAt(
                revertClock = expected.revertClock,
                turnClock = expected.turnClock,
                mainTrackIndex = expected.mainTrackIndex,
                commits = commits,
                timestamp = clock.now(),
                replayThrough = replayThrough,
                expectedLeaseId = leaseId.value,
                pendingDrafts = pendingDrafts,
                sourceEventIds = sourceEventIds,
            )
            // Only a validated model result protects the write itself. Publication is always protected.
            val committed = if (protectCommit) null else persist()
            withContext(NonCancellable) {
                val commitIndex = committed ?: persist()
                onCommit(expected.revertClock, commitIndex, commits)
                commitIndex
            }
        }
    }

    override suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        pendingDrafts: List<PendingToolDraft>?,
    ): Int = writes.withLock {
        val current = ownedFrontier()
        val timestamp = clock.now()
        val index = when {
            patchSettings != null -> {
                require(pendingDrafts == null) { "pendingDrafts cannot be combined with patchSettings." }
                mutableStorage.patchSettingsIfAt(
                    expectedRevertClock = current.revertClock,
                    expectedTurnClock = turnClock,
                    trailingCommits = commits,
                    timestamp = timestamp,
                    expectedLeaseId = leaseId.value,
                    transform = patchSettings,
                )
            }
            commits.isEmpty() && pendingDrafts == null -> null
            else -> mutableStorage.commitIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                mainTrackIndex = null,
                commits = commits,
                timestamp = timestamp,
                expectedLeaseId = leaseId.value,
                pendingDrafts = pendingDrafts,
            )
        }
        index?.also { commitIndex -> onCommit(current.revertClock, commitIndex, commits) } ?: current.mainTrackIndex
    }

    override suspend fun recordResponsesObservation(observation: StableResponsesObservation) {
        // Stop can already have won. Only this non-main-track record is legal while cancelling.
        val current = writes.withLock { ownedFrontier(cleanup = true) }
        commitStrict(current, listOf(observation), replayThrough = null, cleanup = true)
    }

    override suspend fun addPending(pending: PendingRecord): Int = writes.withLock {
        val current = ownedFrontier()
        mutableStorage.addPendingIfAt(
            revertClock = current.revertClock,
            turnClock = turnClock,
            pending = pending,
            timestamp = clock.now(),
            expectedLeaseId = leaseId.value,
        ).also { publishHead() }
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
        clearDecision: PendingClearDecision? = null,
    ): Int =
        writes.withLock {
            val current = ownedFrontier(cleanup)
            mutableStorage.settlePendingIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                pending = pending,
                completed = completed,
                timestamp = clock.now(),
                trailingCommits = trailingCommits,
                expectedLeaseId = leaseId.value,
                patchSettings = patchSettings,
                clearDecision = clearDecision,
            ).also { commitIndex ->
                onCommit(current.revertClock, commitIndex, listOfNotNull(completed) + trailingCommits)
            }
        }

    fun explicitClearHost(decision: PendingClearDecision): ProviderHost = object : ProviderHost by this {
        override suspend fun settlePending(
            pending: PendingRecord,
            completed: AgentCommit.CompletedTool?,
            trailingCommits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        ): Int = settleAt(pending, completed, trailingCommits, patchSettings, cleanup = false, clearDecision = decision)
    }

    suspend fun bindPendingSpawnTerminal(
        pending: PendingSpawnTerminal,
        dispatchTicket: String,
        environmentId: String,
        prepareDeadline: Instant,
    ): BoundPendingSpawnTerminal = writes.withLock {
        val current = ownedFrontier()
        val now = clock.now()
        val dynamic = mutableStorage as? DynamicEventAgentStorage
        if (dynamic != null) {
            dynamic.bindPendingSpawnTerminalIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                expectedLeaseId = leaseId.value,
                pending = pending,
                dispatchTicket = dispatchTicket,
                environmentId = environmentId,
                prepareDeadline = prepareDeadline,
                timestamp = now,
            ).also { if (it.commitIndex != null) publishHead() }
        } else {
            if (pending.terminalId != null && pending.dispatchTicket != null) {
                BoundPendingSpawnTerminal(
                    updatedPending = pending,
                    terminalId = checkNotNull(pending.terminalId),
                    dispatchTicket = checkNotNull(pending.dispatchTicket),
                    commitIndex = null,
                )
            } else {
                val sequence = inMemoryTerminalRefClocks.computeIfAbsent(agentId) { AtomicLong() }
                    .updateAndGet { current -> Math.incrementExact(current) }
                val ref = EnvironmentTerminalRef.forAgent(agentId.value, sequence)
                val bound = pending.copy(terminalId = ref, dispatchTicket = dispatchTicket)
                val idx = mutableStorage.replacePendingIfAt(
                    revertClock = current.revertClock,
                    turnClock = turnClock,
                    oldPending = pending,
                    newPending = bound,
                    timestamp = now,
                    expectedLeaseId = leaseId.value,
                )
                publishHead()
                BoundPendingSpawnTerminal(bound, ref, dispatchTicket, idx)
            }
        }
    }

    suspend fun replacePendingWithTerminalAwait(
        oldPending: PendingSpawnTerminal,
        startedAt: Instant,
        timeoutSeconds: Long,
    ): TerminalAwaitTransition = writes.withLock {
        val current = ownedFrontier()
        val now = clock.now()
        val dynamic = mutableStorage as? DynamicEventAgentStorage
        if (dynamic != null) {
            dynamic.replacePendingWithTerminalAwaitIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                expectedLeaseId = leaseId.value,
                oldPending = oldPending,
                startedAt = startedAt,
                timeoutSeconds = timeoutSeconds,
                timestamp = now,
            ).also { publishHead() }
        } else {
            val ref = checkNotNull(oldPending.terminalId)
            val awaitId = AwaitId(inMemoryAwaitIdCounter.incrementAndGet())
            val newPending = PendingSpawnTerminalAwait(
                callId = oldPending.callId,
                itemId = oldPending.itemId,
                arguments = oldPending.arguments,
                terminalId = ref,
                startedAt = startedAt,
                timeoutAt = startedAt + timeoutSeconds.seconds,
                awaitId = awaitId,
            )
            val idx = mutableStorage.replacePendingIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                oldPending = oldPending,
                newPending = newPending,
                timestamp = now,
                expectedLeaseId = leaseId.value,
            )
            publishHead()
            TerminalAwaitTransition(idx, awaitId, newPending, immediateOutcome = null)
        }
    }

    suspend fun settleBuiltinAwaitsBatch(
        targets: List<PendingRecord>,
        trailingCommits: List<AgentCommit> = emptyList(),
        trailingSourceEventIds: Map<Int, String> = emptyMap(),
        buildCompletedCommit: (PendingRecord, EventOutcome?, Instant) -> AgentCommit.CompletedTool,
    ): BuiltinAwaitBatchSettlementResult = writes.withLock {
        val current = ownedFrontier()
        val dynamic = checkNotNull(mutableStorage as? DynamicEventAgentStorage) {
            "settleBuiltinAwaitsBatch requires DynamicEventAgentStorage."
        }
        val result = dynamic.settleBuiltinAwaitsBatchIfAt(
            revertClock = current.revertClock,
            turnClock = turnClock,
            expectedLeaseId = leaseId.value,
            targets = targets,
            trailingCommits = trailingCommits,
            trailingSourceEventIds = trailingSourceEventIds,
            buildCompletedCommit = buildCompletedCommit,
            timestamp = clock.now(),
        )
        withContext(NonCancellable) {
            onCommit(current.revertClock, result.commitIndex, trailingCommits)
        }
        result
    }

    private suspend fun onCommit(revertClock: RevertClock, commitIndex: Int, commits: List<AgentCommit>) {
        if (commits.any { it.commitType in AgentCommitType.DisplayStreamInvalidatingTypes }) {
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
        notifyCallbacks("commit notification") {
            onCommitsCommitted(agentId, leaseId, revertClock, commitIndex, commits)
        }
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int =
        writes.withLock {
            val frontier = ownedFrontier()
            mutableStorage.replacePendingIfAt(
                revertClock = frontier.revertClock,
                turnClock = turnClock,
                oldPending = oldPending,
                newPending = newPending,
                timestamp = clock.now(),
                expectedLeaseId = leaseId.value,
            ).also { publishHead() }
        }

    suspend fun revert(command: TurnControl.Revert) = writes.withLock {
        val current = ownedFrontier()
        resetTurnSession()
        mutableStorage.revertTo(
            current.revertClock, turnClock, command.untilExclusive - 1,
            expectedLeaseId = leaseId.value, resume = command.resume, commandId = command.commandId,
            verifyLease = { runBlocking { withTimeout(2_000) { ownState() } } },
        ).also {
            revertClock = it.revertClock
            notifyCallbacks("revert notification") { onTurnReverted(agentId, leaseId) }
        }
    }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
        source: AskUserSource?,
    ) = writes.withLock {
        val current = ownedFrontier()
        val timestamp = clock.now()
        val entry = if (source == null) {
            mutableStorage.createAskUser(questions, timestamp, deliveryMode, current.revertClock)
        } else {
            val creation = mutableStorage.createAskUser(questions, timestamp, deliveryMode, current.revertClock, source)
            if (!creation.created) return@withLock creation.entry
            creation.entry
        }
        publishHead()
        notifyCallbacks("ask user notification") {
            onAskUserCreated(agentId, leaseId, current.revertClock, entry)
        }
        entry
    }

    private inline fun notifyCallbacks(action: String, block: TurnNotificationCallbacks.() -> Unit) {
        val callbacks = turnNotificationCallbacks ?: return
        try {
            callbacks.block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            runtimeHostLogger.warn(failure) { "Failed to deliver $action for agent $agentId." }
        }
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
            revertClock = frontier.revertClock,
            turnClock = turnClock,
            mainTrackIndex = frontier.mainTrackIndex,
            commits = listOf(rollbackCommit),
            timestamp = clock.now(),
            expectedLeaseId = leaseId.value,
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
                revertClock = frontier.revertClock,
                turnClock = turnClock,
                mainTrackIndex = frontier.mainTrackIndex,
                commits = listOf(StableContinuationInvalid(reason)),
                timestamp = clock.now(),
                expectedLeaseId = leaseId.value,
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
