package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.AcpHistoryBounds

import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor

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
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.hasImmediateOutcome
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskCleanupOutcome
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskDispatchFence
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
import io.github.stream29.kodex.agentstorage.contract.getPendingToolsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.workspaceOrNull
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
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

    fun observeVersion(): Flow<Long> = snapshots.mapNotNull { it?.version }.distinctUntilChanged()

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
                    it.control == entry.control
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

internal fun TurnControl.AwaitTimeout.matchesActiveAwait(
    phase: AgentState,
    frontier: MainTrackFrontier,
): Boolean = targetEpoch == frontier.revertClock && when (val anchor = anchor) {
    is AwaitTimeoutAnchor.Builtin -> phase is AgentState.AwaitPending && phase.events.any { it.callId == anchor.callId }
    is AwaitTimeoutAnchor.Acp -> false
}

private fun PendingAwaitRecord.targetEventIds(): List<String> = when (this) {
    is PendingAwait -> arguments.eventIds.orEmpty()
    is PendingSpawnTerminalAwait -> listOf(DynamicEventId.Exited(terminalId).encode())
}

internal fun List<PendingRecord>.hasActiveBuiltinAwaitFor(eventId: String): Boolean =
    any { record -> record is PendingAwaitRecord && !record.hasImmediateOutcome && eventId in record.targetEventIds() }

internal fun TurnControl.Steer.pureListenerObservedEventIdOrNull(self: AgentId): String? {
    if (ownerAgentId == self) return null
    val observed = events.singleOrNull() as? Work.Event.DynamicEventObserved ?: return null
    return observed.eventId
}

internal suspend fun KodexAgentStorage.hasValidPreemptingHead(
    commands: List<TurnControl>, frontier: MainTrackFrontier,
): Boolean {
    val ids = commands.filterIsInstance<TurnControl.Steer>().mapNotNullTo(mutableSetOf()) { it.sourceEventId }
    val committed = if (ids.isEmpty()) emptySet() else findCommittedSourceEventIds(ids, frontier.revertClock)
    for (command in commands) {
        if (command.targetEpoch != null && command.targetEpoch != frontier.revertClock) continue
        when (command) {
            is TurnControl.ProgressNote, is TurnControl.AwaitTimeout -> continue
            is TurnControl.Steer -> {
                if (command.sourceEventId in committed) continue
                val self = agentId
                if (self != null) {
                    val observedEventId = command.pureListenerObservedEventIdOrNull(self)
                    if (observedEventId != null &&
                        !getPendingToolsAtOrNull(frontier.mainTrackIndex).orEmpty().hasActiveBuiltinAwaitFor(observedEventId)
                    ) {
                        continue
                    }
                }
                val events = liveSubagentAskSteer(command).events
                val refs = events.terminalExitCandidateRefs()
                val absorbed = findAbsorbedTerminalRefs(frontier.revertClock, frontier.mainTrackIndex, refs)
                if (events.any { it !is StableTerminalExitedEvent || it.terminalId !in absorbed }) return true
            }
            is TurnControl.ReconfigureExecution -> {
                if (command.targetEpoch != frontier.revertClock || command.resume ||
                    command.intent.workspaceOrNull() != null
                ) return true
                val current = getSettingsAtOrNull(frontier.mainTrackIndex) ?: return true
                val request = try {
                    current.resolveIntent(command.intent, frontier.revertClock, null)
                } catch (_: RejectedControl) {
                    return true
                }
                if (request?.isUnchangedGemini(current) != true) return true
            }
            is TurnControl.Revert -> return true
            else -> return false
        }
    }
    return false
}

internal suspend fun KodexAgentStorage.liveSubagentAskSteer(command: TurnControl.Steer): TurnControl.Steer {
    if (command.events.none { it is StableSubagentAskEvent }) return command
    val dynamic = this as? DynamicEventAgentStorage
    return command.copy(events = command.events.filter { event ->
        event !is StableSubagentAskEvent || dynamic?.isPendingSubagentAsk(event) == true
    })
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
    val controls: ControlsMirror,
    private val clock: Clock,
    private val streamPublisher: TurnStreamPublisher?,
    private val streamSink: TurnStreamSink? = streamPublisher as? TurnStreamSink,
    private val turnNotificationCallbacks: TurnNotificationCallbacks? = streamPublisher as? TurnNotificationCallbacks,
    private val readBound: (suspend (AgentId, MainTrackFrontier) -> Long)? = null,
    private val isSubagent: Boolean = false,
) : ProviderHost, AcpHistoryBounds {
    override suspend fun readAcpHistoryBound(frontier: MainTrackFrontier): Long? = readBound?.invoke(agentId, frontier)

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

    suspend fun publishRecoveredTerminalHead() {
        ownedLease()
        val head = mutableStorage.currentHead()
        if (head.revertClock != revertClock) throw RevertClockMismatchException(revertClock, head.revertClock)
        store.publishHead(agentId, head)
    }

    private suspend fun ownedFrontier(cleanup: Boolean = false): MainTrackFrontier {
        if (cleanup) ownedLease() else ownState()
        return mutableStorage.currentMainTrackFrontier().also {
            if (it.revertClock != revertClock) throw RevertClockMismatchException(revertClock, it.revertClock)
            if (it.turnClock != turnClock) throw MainTrackFrontierMismatchException(turnClock, null, it)
        }
    }

    /** Used only after the worker joins. Allows pending settlement, not provider execution. */
    fun pendingCleanupHost(allowStoppedTurn: Boolean = false): ProviderHost = object : ProviderHost by this@RuntimeProviderHost {
        private val writeLeaseId: String? = if (allowStoppedTurn) null else leaseId.value

        override fun turnSession(factory: () -> AgentLlmTurnSession?): AgentLlmTurnSession? = null

        override suspend fun requireActiveTurn() {
            ownedLease()
        }

        override suspend fun currentFrontier(): MainTrackFrontier = writes.withLock { ownedFrontier(cleanup = true) }

        override suspend fun commit(
            expected: MainTrackFrontier,
            commits: List<AgentCommit>,
            replayThrough: Long?,
            expectedPending: List<PendingRecord>?,
        ): Long = commitStrict(
            expected,
            commits,
            replayThrough,
            cleanup = true,
            writeLeaseId = writeLeaseId,
            expectedPending = expectedPending,
        )

        override suspend fun append(
            commits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
            pendingDrafts: List<PendingToolDraft>?,
        ): Long = writes.withLock {
            check(patchSettings == null)
            val current = ownedFrontier(cleanup = true)
            mutableStorage.commitIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                mainTrackIndex = current.mainTrackIndex,
                commits = commits,
                timestamp = clock.now(),
                expectedLeaseId = writeLeaseId,
                pendingDrafts = pendingDrafts,
            ).also { commitIndex -> onCommit(current.revertClock, commitIndex, commits) }
        }

        override suspend fun settlePending(
            pending: PendingRecord,
            completed: AgentCommit.CompletedTool?,
            trailingCommits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        ): Long = settleAt(pending, completed, trailingCommits, patchSettings, cleanup = true, writeLeaseId = writeLeaseId)
    }

    override fun observePreemptingControl(): Flow<Unit> =
        controls.changes.filter { controls.currentOrNull()?.entries?.isNotEmpty() == true }

    override suspend fun currentControlsVersion(): Long = controls.refresh().version

    override fun observeControlsVersion(): Flow<Long> = controls.observeVersion()

    override suspend fun hasValidPreemptingControl(): Boolean {
        val snapshot = controls.refresh()
        return mutableStorage.hasValidPreemptingHead(snapshot.commands, currentFrontier())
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

    suspend fun <T> withControlSource(commandId: String, matches: (AgentCommit) -> Boolean = { it is Resume }, block: suspend () -> T): T =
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
        replayThrough: Long?,
        expectedPending: List<PendingRecord>?,
    ): Long = commitStrict(expected, commits, replayThrough, cleanup = false, expectedPending = expectedPending)

    override suspend fun commitModelResponse(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        pendingDrafts: List<PendingToolDraft>?,
        replayThrough: Long?,
    ): Long = commitStrict(expected, commits, replayThrough, cleanup = false, pendingDrafts = pendingDrafts, protectCommit = true)

    suspend fun commitFailureBatch(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        sourceEventIds: Map<Int, String>,
        cleanup: Boolean,
        allowStoppedTurn: Boolean = false,
    ): Long = commitStrict(
        expected = expected,
        commits = commits,
        replayThrough = null,
        cleanup = cleanup,
        writeLeaseId = if (allowStoppedTurn) null else leaseId.value,
        explicitSourceEventIds = sourceEventIds,
    )

    suspend fun commitProgressNote(command: TurnControl.ProgressNote): Long = writes.withLock {
        persistProgressNoteLocked(command)
    }

    override suspend fun drainDeferredProgressNotes() {
        writes.withLock {
            while (true) {
                val current = ownedFrontier()
                val snapshot = controls.refresh()
                val candidate = snapshot.entries.firstNotNullOfOrNull { raw ->
                    val valid = raw as? QueuedControlEntry.Valid ?: return@firstNotNullOfOrNull null
                    val note = valid.control as? TurnControl.ProgressNote ?: return@firstNotNullOfOrNull null
                    valid to note
                } ?: return
                val (entry, note) = candidate
                if (note.targetEpoch != current.revertClock) {
                    controls.ackExact(entry, snapshot.version) {}
                    continue
                }
                persistProgressNoteLocked(note, current)
                controls.ackExact(entry, snapshot.version) {}
            }
        }
    }

    private suspend fun persistProgressNoteLocked(
        command: TurnControl.ProgressNote,
        frontier: MainTrackFrontier? = null,
    ): Long {
        val current = frontier ?: ownedFrontier()
        if (command.targetEpoch != current.revertClock) {
            throw RevertClockMismatchException(command.targetEpoch, current.revertClock)
        }
        val commitIndex = mutableStorage.appendProgressNoteIfAt(
            expectedRevertClock = current.revertClock,
            expectedTurnClock = turnClock,
            message = command.message,
            sourceEventId = "control:${command.commandId}",
            timestamp = clock.now(),
            verifyLease = { runBlocking { withTimeout(2_000) { ownState() } } },
        )
        onCommit(current.revertClock, commitIndex, listOf(IndexEvent.NoSteer.ProgressNote(command.message)))
        return commitIndex
    }

    private suspend fun commitStrict(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Long?,
        cleanup: Boolean,
        pendingDrafts: List<PendingToolDraft>? = null,
        protectCommit: Boolean = false,
        writeLeaseId: String? = leaseId.value,
        expectedPending: List<PendingRecord>? = null,
        explicitSourceEventIds: Map<Int, String> = emptyMap(),
    ): Long {
        require((replayThrough == null && expectedPending == null) || !cleanup) {
            "Cleanup host does not permit replay-fenced or pending-fenced commits."
        }
        return writes.withLock {
            val actual = ownedFrontier(cleanup)
            if (expected.revertClock != actual.revertClock) {
                throw RevertClockMismatchException(expected.revertClock, actual.revertClock)
            }
            if (expected != actual) {
                throw MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex, actual)
            }
            val sourceEventIds = buildMap {
                putAll(explicitSourceEventIds)
                if (cleanup && commits.lastOrNull()?.commitType == CommitType.CompletedFailure) {
                    putIfAbsent(commits.lastIndex, expected.failureReceipt)
                } else if (isEmpty()) {
                    commitSource?.let { (id, matches) ->
                        commits.indexOfFirst(matches).takeIf { it >= 0 }?.let { put(it, id) }
                    }
                }
            }
            suspend fun persist() = mutableStorage.commitIfAt(
                revertClock = expected.revertClock,
                turnClock = expected.turnClock,
                mainTrackIndex = expected.mainTrackIndex,
                commits = commits,
                timestamp = clock.now(),
                replayThrough = replayThrough,
                expectedLeaseId = writeLeaseId,
                pendingDrafts = pendingDrafts,
                sourceEventIds = sourceEventIds,
                expectedPending = expectedPending,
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
    ): Long = writes.withLock {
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

    override suspend fun addPending(pending: PendingRecord): Long = writes.withLock {
        val current = ownedFrontier()
        mutableStorage.addPendingIfAt(
            revertClock = current.revertClock,
            turnClock = turnClock,
            pending = pending,
            timestamp = clock.now(),
            expectedLeaseId = leaseId.value,
        ).also { notifyLocalWrite() }
    }

    override suspend fun settlePending(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Long = settleAt(pending, completed, trailingCommits, patchSettings, cleanup = false)

    private suspend fun settleAt(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        cleanup: Boolean,
        writeLeaseId: String? = leaseId.value,
    ): Long =
        writes.withLock {
            val current = ownedFrontier(cleanup)
            mutableStorage.settlePendingIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                pending = pending,
                completed = completed,
                timestamp = clock.now(),
                trailingCommits = trailingCommits,
                expectedLeaseId = writeLeaseId,
                patchSettings = patchSettings,
            ).also { commitIndex ->
                onCommit(current.revertClock, commitIndex, listOfNotNull(completed) + trailingCommits)
            }
        }

    suspend fun bindPendingSpawnTerminal(
        pending: PendingSpawnTerminal,
        dispatchTicket: String,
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
                timestamp = now,
            )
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
                notifyLocalWrite()
                BoundPendingSpawnTerminal(bound, ref, dispatchTicket, idx)
            }
        }
    }

    suspend fun replacePendingWithTerminalAwait(
        oldPending: PendingSpawnTerminal,
        startedAt: Instant,
        timeoutSeconds: Long,
        cleanup: Boolean = false,
        recovering: Boolean = false,
    ): TerminalAwaitTransition = writes.withLock {
        val current = ownedFrontier(cleanup)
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
            )
        } else {
            val ref = checkNotNull(oldPending.terminalId)
            val newPending = PendingSpawnTerminalAwait(
                callId = oldPending.callId,
                itemId = oldPending.itemId,
                arguments = oldPending.arguments,
                terminalId = ref,
                startedAt = startedAt,
                timeoutAt = (if (recovering) now else startedAt) + timeoutSeconds.seconds,
            )
            val idx = mutableStorage.replacePendingIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                oldPending = oldPending,
                newPending = newPending,
                timestamp = now,
                expectedLeaseId = leaseId.value,
            )
            notifyLocalWrite()
            TerminalAwaitTransition(idx, newPending)
        }
    }

    suspend fun settleBuiltinAwaitsBatch(
        targets: List<PendingRecord>,
        trailingCommits: List<AgentCommit> = emptyList(),
        trailingSourceEventIds: Map<Int, String> = emptyMap(),
        inboundOccurred: EventOutcome.Occurred? = null,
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
            inboundOccurred = inboundOccurred,
            buildCompletedCommit = buildCompletedCommit,
            timestamp = clock.now(),
        )
        withContext(NonCancellable) {
            onCommit(current.revertClock, result.commitIndex, trailingCommits)
        }
        result
    }

    private suspend fun onCommit(revertClock: RevertClock, commitIndex: Long, commits: List<AgentCommit>) {
        if (commits.any { it.commitType in CommitType.DisplayStreamInvalidatingTypes }) {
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
        notifyLocalWrite()
        notifyCallbacks("commit notification") {
            onCommitsCommitted(agentId, leaseId, revertClock, commitIndex, commits)
        }
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Long =
        writes.withLock {
            val frontier = ownedFrontier()
            mutableStorage.replacePendingIfAt(
                revertClock = frontier.revertClock,
                turnClock = turnClock,
                oldPending = oldPending,
                newPending = newPending,
                timestamp = clock.now(),
                expectedLeaseId = leaseId.value,
            ).also { notifyLocalWrite() }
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
        require(source == null) {
            "ACP native ask creation requires an expectedAcpCursor."
        }
        val current = ownedFrontier()
        val entry = mutableStorage.createAskUser(questions, clock.now(), deliveryMode, current.revertClock)
        publishCreatedAskUser(current.revertClock, entry)
        entry
    }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
        source: AskUserSource.AcpNative,
        expectedAcpCursor: HistoryPosition,
    ) = writes.withLock {
        val current = ownedFrontier()
        val timestamp = clock.now()
        val fence = AcpNativeAskDispatchFence(
            revertClock = current.revertClock,
            turnClock = turnClock,
            cursorCommitIndex = expectedAcpCursor.commitIndex,
            cursorPartIndex = expectedAcpCursor.partIndex,
            externalSessionId = source.externalSessionId,
            expectedLeaseId = leaseId.value,
        )
        val creation = mutableStorage.createAskUser(
            questions,
            timestamp,
            deliveryMode,
            current.revertClock,
            source,
            acpDispatchFence = fence,
        )
        if (!creation.created) return@withLock creation.entry
        publishCreatedAskUser(current.revertClock, creation.entry)
        creation.entry
    }

    private suspend fun publishCreatedAskUser(
        revertClock: RevertClock,
        entry: io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry,
    ) {
        notifyLocalWrite()
        if (!isSubagent && entry.isPending) {
            notifyCallbacks("ask user notification") {
                onAskUserCreated(agentId, leaseId, revertClock, entry.askId)
            }
        }
    }

    override suspend fun withdrawPendingAcpNativeAsksSinceCursor(
        cursorPosition: HistoryPosition,
        externalSessionId: String,
    ): AcpNativeAskCleanupOutcome = writes.withLock {
        val current = ownedFrontier()
        val fence = AcpNativeAskDispatchFence(
            revertClock = current.revertClock,
            turnClock = turnClock,
            cursorCommitIndex = cursorPosition.commitIndex,
            cursorPartIndex = cursorPosition.partIndex,
            externalSessionId = externalSessionId,
            expectedLeaseId = leaseId.value,
        )
        mutableStorage.withdrawPendingAcpNativeAsksIfAtCursor(fence, clock.now()).also { outcome ->
            if (outcome == AcpNativeAskCleanupOutcome.Withdrawn) {
                notifyLocalWrite()
            }
        }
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

    override suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
        historyUpperBound: Long?,
    ): Boolean {
        return writes.withLock {
            val frontier = ownedFrontier(cleanup = true)
            if (frontier.mainTrackIndex == 0L) return@withLock false
            val settings = mutableStorage.getSettingsAtOrNull(frontier.mainTrackIndex) ?: return@withLock false
            val active = mutableStorage.activeAcpContinuationWithIndex(settings, frontier) ?: return@withLock false
            if (active.cursor.externalSessionId != externalSessionId) return@withLock false
            mutableStorage.commitIfAt(
                revertClock = frontier.revertClock,
                turnClock = turnClock,
                mainTrackIndex = frontier.mainTrackIndex,
                commits = listOf(Continuation.Invalid(reason, historyUpperBound)),
                timestamp = clock.now(),
                expectedLeaseId = leaseId.value,
            )
            notifyLocalWrite()
            true
        }
    }

    private suspend fun notifyLocalWrite() {
        // PostgreSQL already enqueued the exact committed head before returning.
        if (mutableStorage is DynamicEventAgentStorage) return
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
