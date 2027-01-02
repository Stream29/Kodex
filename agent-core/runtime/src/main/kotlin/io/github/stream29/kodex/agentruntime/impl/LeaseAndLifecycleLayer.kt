@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.*
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ResumeIntent
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoffObserver
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.*
import kotlin.time.*
import kotlin.uuid.Uuid

private val leaseLogger = KotlinLogging.logger {}
private const val SYNC_OWNERSHIP_TIMEOUT_MS: Long = 2_000L
private const val MAX_POSITION_READ_RETRIES: Int = 8
private const val MAX_EXACT_SEAL_RETRIES: Int = 4
private const val MAX_NOTE_ACK_RETRIES: Int = 4

/** Fixed opening cwd, clocks, and runner identity bound when L issues a new turn clock. */
internal data class TurnOpeningBinding(
    val revertClock: RevertClock, val turnClock: TurnClock, val cwd: AgentCwd?, val runner: AgentRunnerSettings?,
)
/** Durable cancellation-debt state inspected before opening a new turn clock or silently parking. */
internal sealed interface TurnCancellationDebtStatus {
    data object Clear : TurnCancellationDebtStatus
    data class Pending(val turnClock: TurnClock, val reason: TurnStopReason) : TurnCancellationDebtStatus
    data object Unproven : TurnCancellationDebtStatus
}
/** Real durable proof returned by T's atomic cancellation or terminal-failure settlement batch. */
internal sealed interface TurnCancellationSettlementProof {
    data class Written(val commitIndex: Long, val ackableNoteSourceIds: Set<String> = emptySet()) : TurnCancellationSettlementProof
    data class AlreadySettled(val commitIndex: Long, val ackableNoteSourceIds: Set<String> = emptySet()) : TurnCancellationSettlementProof
    data object SuccessWon : TurnCancellationSettlementProof
    data class Unproven(val detail: String) : TurnCancellationSettlementProof
}
/**
 * Narrow R5 §3.4–3.5 companion & durable cancellation-debt contract left interface-only for the R5
 * original holder to bind. Never fabricates `issued`, continuity, or cleared cancellation debt.
 */
internal interface TurnCompanionBridge {
    suspend fun checkRunGenerationContinuous(): Boolean
    suspend fun inspectCancellationDebt(expected: ExecutionBoundary): TurnCancellationDebtStatus
    suspend fun preBindClock(leaseId: TurnLeaseId, proposed: TurnClock)
    suspend fun publishIssuedClock(leaseId: TurnLeaseId, issued: TurnClock, workBoundary: TurnWorkBoundary)
    suspend fun installCancellationHandoff(turnClock: TurnClock, leaseId: TurnLeaseId, reason: TurnStopReason)
    suspend fun confirmCancellationDebtCleared(turnClock: TurnClock, proof: TurnCancellationSettlementProof): Boolean
}
/** Narrow T-owned atomic freeze and settlement port used by L on Stop, terminal failure, and cleanup. */
internal interface LeaseSettlementPort {
    suspend fun settleCancellation(
        leaseId: TurnLeaseId, turn: TurnState.Active, position: DurablePosition,
        snapshot: RawControlsSnapshot, reason: TurnStopReason, handoff: Boolean,
    ): TurnCancellationSettlementProof
    suspend fun settleTerminalFailure(
        leaseId: TurnLeaseId, position: DurablePosition, snapshot: RawControlsSnapshot, code: String, message: String,
    ): TurnCancellationSettlementProof
    suspend fun settleInterruptedOrdinaryTools(leaseId: TurnLeaseId, position: DurablePosition)
}
/** Per-Agent lease authority driven by [LeaseAndLifecycleLayer] and read by inner layers without circularity. */
internal class TurnLeaseContext(val agentId: AgentId, val store: TurnStore) {
    @Volatile private var activeLeaseId: TurnLeaseId? = null
    @Volatile private var activeBinding: TurnOpeningBinding? = null
    val currentLeaseIdOrNull: TurnLeaseId? get() = activeLeaseId
    val openingBindingOrNull: TurnOpeningBinding? get() = activeBinding
    fun requireLeaseId(): TurnLeaseId = activeLeaseId ?: throw TurnOwnershipLost()
    internal fun attach(leaseId: TurnLeaseId) { activeLeaseId = leaseId; activeBinding = null }
    internal fun bindTurn(frontier: MainTrackFrontier, cwd: AgentCwd?, runner: AgentRunnerSettings?) {
        activeBinding = TurnOpeningBinding(frontier.revertClock, frontier.turnClock, cwd, runner)
    }
    internal fun clear() { activeBinding = null; activeLeaseId = null }
    suspend fun verifyOwnership(): TurnLeaseId {
        currentCoroutineContext().ensureActive()
        val leaseId = requireLeaseId()
        return leaseId.also { checkLiveOwnership(it, store.getTurnState(agentId)) }
    }
    fun verifyOwnershipSync() {
        val leaseId = requireLeaseId()
        checkLiveOwnership(leaseId, runBlocking { withTimeout(SYNC_OWNERSHIP_TIMEOUT_MS) { store.getTurnState(agentId) } })
    }
    fun verifyOwnershipAndRecordRevertedHeadSync(retainedTail: Long) {
        val leaseId = requireLeaseId()
        runBlocking {
            withTimeout(SYNC_OWNERSHIP_TIMEOUT_MS) {
                val state = store.getTurnState(agentId)
                checkLiveOwnership(leaseId, state)
                val active = state as TurnState.Active
                val boundary = active.workBoundary ?: return@withTimeout
                if (boundary.revertedHeadIndex == retainedTail) return@withTimeout
                val updated = active.copy(workBoundary = boundary.copy(revertedHeadIndex = retainedTail))
                if (!store.transitionTurnState(agentId, active, updated)) {
                    checkLiveOwnership(leaseId, store.getTurnState(agentId))
                    throw TurnOwnershipLost(leaseId)
                }
            }
        }
    }
    fun matchesOpeningBinding(position: DurablePosition, settings: KodexAgentSettings): Boolean {
        val b = activeBinding ?: return false
        return position.boundary.status == TurnStatus.Open && position.boundary.frontier.revertClock == b.revertClock &&
            position.boundary.frontier.turnClock == b.turnClock && (b.cwd == null || settings.cwd == b.cwd)
    }
    private fun checkLiveOwnership(leaseId: TurnLeaseId, state: TurnState) {
        val live = state as? TurnState.Active
        if (live?.leaseId != leaseId) throw TurnOwnershipLost(leaseId)
        if (live.phase is TurnPhase.Cancelling) throw TurnStopRequested()
    }
}
/** Adapts [TurnLeaseContext] into Q's narrow [ControlStateAccess] without exposing lease acquisition/release. */
internal fun TurnLeaseContext.asControlStateAccess(
    storage: MutableKodexAgentStorage, admission: ExecutionAdmission,
): ControlStateAccess = object : ControlStateAccess {
    override val agentId: AgentId get() = this@asControlStateAccess.agentId
    override val storage: MutableKodexAgentStorage get() = storage
    override val admission: ExecutionAdmission get() = admission
    override val leaseId: String get() = requireLeaseId().value
    override suspend fun verifyOwnership() { this@asControlStateAccess.verifyOwnership() }
    override fun verifyOwnershipSync() = this@asControlStateAccess.verifyOwnershipSync()
    override fun verifyOwnershipAndRecordRevertedHeadSync(retainedTail: Long) =
        this@asControlStateAccess.verifyOwnershipAndRecordRevertedHeadSync(retainedTail)
    override suspend fun readControls(): RawControlsSnapshot = store.listRawControlsWithVersion(agentId)
    override fun observeControlSignals(): Flow<Long> = store.subscribeControls(agentId).map { it.version }
    override suspend fun ackControl(rawToken: String, expectedVersion: Long, expectedIndex: Int): Boolean =
        store.ackControl(agentId, requireLeaseId(), rawToken, expectedVersion, expectedIndex)
    override suspend fun pruneControls(oldRevertClock: RevertClock) { store.pruneControls(agentId, oldRevertClock) }
    override suspend fun publishHead(head: TimelineHead) = store.publishHead(agentId, head)
    override suspend fun publishTurnError(error: TurnError) = store.publishTurnError(agentId, error)
}
private data class LoopProgressKey(val boundary: ExecutionBoundary, val controlsVersion: Long)
private class LeaseReleaseState {
    @Volatile var finishResult: CompletableDeferred<Boolean>? = null
    @Volatile var boundTurnClock: TurnClock? = null
    @Volatile var boundInitialFrontier: MainTrackFrontier? = null
    var released: Boolean = false; var parked: Boolean = false; var silentIdleExit: Boolean = false
    var completedNotified: Boolean = false; var ranTurn: Boolean = false
}
/**
 * RL33 §2 & §3 outermost layer (`L -> Q -> T -> W -> Retry -> Sample`) owning per-Agent lease
 * acquisition, strict [TurnLeaseOrigin] dispatch, structured renewal, silent pre-turn drain without
 * opening a clock, clock issuance, cancellation-first settlement, and conditional Redis-then-PG exit.
 */
internal class LeaseAndLifecycleLayer(
    private val leaseContext: TurnLeaseContext, private val storage: MutableKodexAgentStorage,
    private val controlView: ControlView, private val settlement: LeaseSettlementPort,
    private val companion: TurnCompanionBridge, private val inner: RuntimeLayer,
    private val recoverInterruptedTurns: Boolean = false, private val wakeupConditionalStart: Boolean = false,
    private val turnStreamSink: TurnStreamSink? = null, private val turnNotificationCallbacks: TurnNotificationCallbacks? = null,
    private val timeSource: TimeSource = TimeSource.Monotonic, private val verifyBeforeStart: suspend () -> Unit = {},
    private val nextLeaseId: () -> TurnLeaseId = { TurnLeaseId(Uuid.random().toString()) },
) : RuntimeLayer {
    private val agentId: AgentId get() = leaseContext.agentId
    private val store: TurnStore get() = leaseContext.store
    private val inFlight = AtomicBoolean(false)

    override suspend fun resume() = drainControls()
    suspend fun drainControls(onLeaseAcquired: () -> Unit = {}) {
        if (!inFlight.compareAndSet(false, true)) throw TurnAlreadyActiveException("Concurrent drainControls re-entry for agent ${agentId.value}.")
        try { runDrain(onLeaseAcquired) } finally { inFlight.set(false) }
    }

    private suspend fun runDrain(onLeaseAcquired: () -> Unit): Unit = supervisorScope {
        val ownerDispatcher = currentCoroutineContext()[ContinuationInterceptor] ?: EmptyCoroutineContext
        val leaseId = nextLeaseId()
        require(!leaseId.isParkedStopLease()) { "Regular leaseId required, got '${leaseId.value}'." }
        var acquiredMark: TimeMark? = null
        val verifyAndMark: suspend () -> Unit = { verifyBeforeStart(); acquiredMark = timeSource.markNow() }
        val lease = if (wakeupConditionalStart) store.startTurnForWakeup(agentId, leaseId, verifyAndMark) ?: return@supervisorScope
        else store.startTurn(agentId, leaseId, verifyAndMark)
        val initialMark = checkNotNull(acquiredMark) { "TurnStore.startTurn must invoke verifyBeforeStart." }
        val origin = lease.origin.takeIf { it == TurnLeaseOrigin.Fresh || it == TurnLeaseOrigin.InheritedCancellation }
            ?: throw RecoverableTurnInterruptionException("Refusing unproven or unsupported TurnLease.origin=${lease.origin} for agent=${agentId.value}.")
        val release = LeaseReleaseState(); val authority = AcpTurn(agentId, leaseId)
        leaseContext.attach(leaseId)
        try {
            if (origin == TurnLeaseOrigin.InheritedCancellation) withContext(NonCancellable + authority) { runInheritedCancellation(lease, release, onLeaseAcquired) }
            else runFreshLease(lease, initialMark, ownerDispatcher, authority, release, onLeaseAcquired)
        } finally { leaseContext.clear() }
    }
    private suspend fun runFreshLease(
        lease: TurnLease, initialMark: TimeMark, ownerDispatcher: CoroutineContext,
        authority: AcpTurn, release: LeaseReleaseState, onLeaseAcquired: () -> Unit,
    ): Unit = supervisorScope {
        val leaseId = lease.leaseId
        val handoffObserver = StorageHandoffObserver()
        var observation: TurnExecutionObservation? = null
        val worker = async(authority + handoffObserver, start = CoroutineStart.LAZY) {
            if (drainPreTurnAndParkIfIdle(leaseId, release, onLeaseAcquired)) return@async
            val opening = openNewTurnClock(leaseId, release)
            observation = currentCoroutineContext()[TurnExecutionObserver]?.start?.invoke(agentId, leaseId.value)
            release.ranTurn = true; onLeaseAcquired()
            withContext(observation ?: EmptyCoroutineContext) { runBoundTurnAndExit(leaseId, opening, release) }
        }
        val leaseObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                store.subscribeTurnState(agentId).collect { active ->
                    if (release.finishResult == null) when {
                        active !is TurnState.Active || active.leaseId != leaseId -> worker.cancel(TurnOwnershipLost(leaseId))
                        active.phase is TurnPhase.Cancelling -> worker.cancel(TurnStopRequested())
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { worker.cancel(CancellationException("Turn subscription failed.", e)) }
        }
        val heartbeats = launch(Dispatchers.IO) { runStructuredHeartbeats(lease, initialMark, ownerDispatcher, worker, release) }
        var outcome = TurnExecutionObservation.Outcome.Failure; var failure: Throwable? = null
        try {
            worker.await()
            outcome = if (release.parked) TurnExecutionObservation.Outcome.Parked else TurnExecutionObservation.Outcome.Success
        } catch (e: Throwable) {
            failure = e; outcome = if (e.containsStorageHandoff() || handoffObserver.observed) TurnExecutionObservation.Outcome.Interrupted else classifyOutcome(e)
            if (!e.containsStorageHandoff() && !handoffObserver.observed && (e !is CancellationException || e.cause != null)) {
                leaseLogger.warn(e) { "Turn $leaseId for agent=${agentId.value} ended: ${e.diagnosticMessage()}" }
                currentCoroutineContext()[TurnReportedFailures]?.markReported(e)
            }
            throw e
        } finally {
            withContext(NonCancellable + authority) {
                var cleanupHandoff = false
                try {
                    worker.cancelAndJoin(); leaseObserver.cancelAndJoin(); heartbeats.cancelAndJoin()
                    if (failure.containsStorageHandoff() || handoffObserver.observed) {
                        cleanupHandoff = true
                        // P1-10: After StorageHandoff or a cancel-race handoff observation, stop renewal
                        // and release local resources only; never execute Redis DEL/PUBLISH/settlement.
                    } else if (!release.released) {
                        withContext(handoffObserver) {
                            settleOnExit(lease, release, failure)
                        }
                        if (handoffObserver.observed) cleanupHandoff = true
                    }
                } catch (cleanup: Throwable) {
                    if (cleanup.containsStorageHandoff() || handoffObserver.observed) {
                        cleanupHandoff = true
                    }
                    val primary = failure ?: throw cleanup
                    if (primary !== cleanup && !cleanup.containsStorageHandoff()) {
                        primary.addSuppressed(cleanup)
                        if (cleanup !is CancellationException || cleanup.cause != null) leaseLogger.warn(cleanup) { "Turn $leaseId cleanup for agent=${agentId.value} failed." }
                    }
                } finally {
                    val handoffActive = cleanupHandoff || failure.containsStorageHandoff() || handoffObserver.observed
                    if (!release.completedNotified && !release.silentIdleExit && !handoffActive) {
                        bestEffort("notifyTurnTerminated agent=${agentId.value}") { turnNotificationCallbacks?.onTurnTerminated(agentId, leaseId) }
                    }
                    observation?.finish(if (handoffActive) TurnExecutionObservation.Outcome.Interrupted else outcome, release.ranTurn)
                }
            }
        }
    }
    private suspend fun drainPreTurnAndParkIfIdle(leaseId: TurnLeaseId, release: LeaseReleaseState, onLeaseAcquired: () -> Unit): Boolean {
        var lastSilentKey: LoopProgressKey? = null; var sealMisses = 0
        while (true) {
            leaseContext.verifyOwnership()
            val pos = readPositionRetryingDrift(); requireCancellationDebtClear(pos.boundary)
            if (pos.boundary.status == TurnStatus.Open) {
                requireRunGenerationContinuous("sealing lingering open turn")
                if (storage.sealTurnIfAt(pos.boundary, TurnStatus.Parked)) {
                    sealMisses = 0; if (storage !is DynamicEventAgentStorage) publishHeadBestEffort(storage.currentHead())
                } else if (++sealMisses >= MAX_EXACT_SEAL_RETRIES) {
                    throw RecoverableTurnInterruptionException("Lingering open turn drifted repeatedly at ${pos.boundary}.")
                }
                continue
            }
            val snap = store.listRawControlsWithVersion(agentId); val proj = projectControls(pos, snap, storage)
            val key = LoopProgressKey(pos.boundary, snap.version)
            if (proj.selected != null) {
                sealMisses = 0
                if (proj.selectedKind != SelectedControlKind.MainControl) { inner.resume(); lastSilentKey = null; continue }
                if (lastSilentKey != key) { inner.resume(); lastSilentKey = key; continue }
                return false
            }
            lastSilentKey = null
            when (pos.boundary.status) {
                TurnStatus.Interrupted -> {
                    if (pos.hasInterruptedWork()) return false
                    if (storage.sealTurnIfAt(pos.boundary, TurnStatus.Parked)) sealMisses = 0
                    else if (++sealMisses >= MAX_EXACT_SEAL_RETRIES) throw RecoverableTurnInterruptionException("Interrupted turn drifted at ${pos.boundary}.")
                }
                TurnStatus.Parked -> {
                    sealMisses = 0
                    if (pos.wakesParkedWithoutControls()) return false
                    if (finishIdle(leaseId, snap.version, release) { release.parked = pos.isParkedOutcome(); release.silentIdleExit = true }) {
                        onLeaseAcquired(); return true
                    }
                }
                TurnStatus.Open -> Unit
            }
        }
    }
    private suspend fun openNewTurnClock(leaseId: TurnLeaseId, release: LeaseReleaseState): TurnOpeningBinding {
        leaseContext.verifyOwnership()
        val preOpen = readPositionRetryingDrift(); requireCancellationDebtClear(preOpen.boundary)
        if (preOpen.boundary.status == TurnStatus.Open) requireRunGenerationContinuous("settling prior open turn during beginTurn")
        val previousClock = preOpen.boundary.frontier.turnClock; val proposedClock = nextTurnClock(previousClock)
        val initial = TurnState.Active(leaseId); val proposed = TurnState.Active(leaseId, turnClock = proposedClock)
        if (!store.transitionTurnState(agentId, initial, proposed)) throwOwnershipOrStop(leaseId)
        companion.preBindClock(leaseId, proposedClock)
        val preBeginHead = if (storage !is DynamicEventAgentStorage) storage.currentHead() else null
        val (beginHead, frontier) = issueTurnClock(leaseId, previousClock, proposed)
        checkNoStorageHandoff()
        check(frontier.turnClock == proposedClock) { "beginTurn issued ${frontier.turnClock.value}, expected ${proposedClock.value}." }
        release.boundTurnClock = frontier.turnClock; release.boundInitialFrontier = frontier
        val workBoundary = TurnWorkBoundary(frontier.revertClock, frontier.mainTrackIndex)
        if (!recoveryOperation { store.transitionTurnState(agentId, proposed, proposed.copy(workBoundary = workBoundary)) }) throwOwnershipOrStop(leaseId)
        checkNoStorageHandoff()
        companion.publishIssuedClock(leaseId, frontier.turnClock, workBoundary)
        if (preBeginHead != null && beginHead != preBeginHead) publishHeadBestEffort(beginHead)
        leaseContext.bindTurn(frontier, preOpen.settings?.cwd, preOpen.settings?.runner)
        return checkNotNull(leaseContext.openingBindingOrNull)
    }
    private suspend fun runBoundTurnAndExit(leaseId: TurnLeaseId, opening: TurnOpeningBinding, release: LeaseReleaseState) {
        inner.resume(); var lastKey: LoopProgressKey? = null
        while (true) {
            leaseContext.verifyOwnership()
            val endPos = readPositionRetryingDrift()
            if (endPos.boundary.frontier.turnClock != opening.turnClock || endPos.boundary.status != TurnStatus.Open) throw TurnOwnershipLost(leaseId)
            if (endPos.boundary.frontier.revertClock != opening.revertClock || (opening.cwd != null && endPos.settings?.cwd != opening.cwd)) {
                val wakeEvenIfIdle = endPos.hasInterruptedWork()
                if (releaseActiveWithGuard(leaseId, wakeEvenIfIdle, release) == TurnReleasePhase.Cancelling) throw TurnStopRequested()
                release.parked = !wakeEvenIfIdle && endPos.isParkedOutcome()
                sealExactClockBestEffort(opening.turnClock, endPos.boundary, leaseId); return
            }
            val snap = store.listRawControlsWithVersion(agentId); val key = LoopProgressKey(endPos.boundary, snap.version)
            val qVer = controlView.lastObservedVersion; val proj = projectControls(endPos, snap, storage)
            if ((qVer != null && qVer != snap.version) || proj.selected != null || !endPos.canNormallyRelease()) {
                if (lastKey == key) throw RecoverableTurnInterruptionException("Turn made no progress before normal release at ${endPos.boundary} v=${snap.version}.")
                lastKey = key; inner.resume(); continue
            }
            lastKey = null
            if (finishIdle(leaseId, snap.version, release) {
                    release.parked = endPos.isParkedOutcome(); sealExactClockBestEffort(opening.turnClock, endPos.boundary, leaseId)
                    if (!release.parked && endPos.execution.state is AgentState.Completed.Success && !isStorageHandoffObserved()) {
                        release.completedNotified = true
                        bestEffort("notifyTurnCompleted agent=${agentId.value}") { turnNotificationCallbacks?.onTurnCompleted(agentId, leaseId) }
                    }
                }
            ) return
        }
    }
    private suspend fun runInheritedCancellation(lease: TurnLease, release: LeaseReleaseState, onLeaseAcquired: () -> Unit) =
        withRecoveryLease(lease, timeSource, { store.heartbeatTurn(agentId, lease.leaseId) }) { stopRenewal ->
            val handoffObserver = StorageHandoffObserver()
            val leaseId = lease.leaseId
            val settleClock = withContext(handoffObserver) {
                val inherited = (recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active)?.takeIf { it.leaseId == leaseId }
                    ?: throw TurnOwnershipLost(leaseId)
                val cancellation = inherited.phase as? TurnPhase.Cancelling ?: throw TurnOwnershipLost(leaseId)
                val pos = readPositionRetryingDrift(); val prevClock = pos.boundary.frontier.turnClock; val proposed = inherited.turnClock
                var clock: TurnClock? = null
                if (proposed == prevClock) {
                    settleBoundCancellation(leaseId, inherited, cancellation.reason, handoff = true); clock = prevClock
                } else if (canReserveUnboundResumingCancel(inherited, cancellation.reason, pos)) {
                    var turn = inherited
                    if (proposed == null) {
                        val nextClock = nextTurnClock(prevClock); turn = inherited.copy(turnClock = nextClock)
                        if (!recoveryOperation { store.transitionTurnState(agentId, inherited, turn) }) throw TurnOwnershipLost(leaseId)
                        companion.preBindClock(leaseId, nextClock)
                    }
                    val (_, frontier) = recoveryOperation { issueTurnClock(leaseId, prevClock, turn) }
                    settleBoundCancellation(leaseId, turn, cancellation.reason, handoff = true); clock = frontier.turnClock
                } else requireCancellationDebtClear(pos.boundary)
                clock
            }
            if (handoffObserver.observed) throw StorageHandoff()
            stopRenewal(); store.releaseAndWake(agentId, leaseId, stopSettled = true); release.released = true
            settleClock?.let { sealExactClockBestEffort(it, null, leaseId) }; onLeaseAcquired()
        }
    private suspend fun settleOnExit(lease: TurnLease, release: LeaseReleaseState, failure: Throwable?) =
        withRecoveryLease(lease, timeSource, { store.heartbeatTurn(agentId, lease.leaseId) }) { stopRenewal ->
            val leaseId = lease.leaseId
        val live = (recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active)?.takeIf { it.leaseId == leaseId } ?: return@withRecoveryLease
        val cancelling = live.phase as? TurnPhase.Cancelling
        if (cancelling != null) {
            checkNoStorageHandoff()
            val clock = live.turnClock ?: run {
                stopRenewal()
                revokeSealedStreamBestEffort(leaseId)
                return@withRecoveryLease
            }
            settleBoundCancellation(leaseId, live, cancelling.reason, handoff = false)
            checkNoStorageHandoff()
            stopRenewal(); releaseStopSettledAndSeal(leaseId, clock, release); return@withRecoveryLease
        }
        val retain = failure is InvalidTerminalHistory || failure is RecoverableTurnInterruptionException || (recoverInterruptedTurns && failure is CancellationException)
        if (retain && recoverInterruptedTurns) {
            checkNoStorageHandoff()
            stopRenewal()
            revokeSealedStreamBestEffort(leaseId)
            return@withRecoveryLease
        }
        val terminalFailure = failure?.takeUnless { it.isNonTerminalExit() }
        val pos = readPositionRetryingDrift(); val ownsClock = live.turnClock != null && pos.boundary.frontier.turnClock == live.turnClock
        checkNoStorageHandoff()
        var terminalCommitted = false
        if (terminalFailure != null && ownsClock) {
            if (isAlreadyCommittedTerminalOrHandover(pos, release.boundInitialFrontier)) {
                terminalCommitted = true; if (pos.paused) release.parked = true
                checkNoStorageHandoff(); publishHeadBestEffort(storage.currentHead())
            } else {
                val snap = recoveryOperation { store.listRawControlsWithVersion(agentId) }; val msg = terminalFailure.diagnosticMessage()
                val proof = settlement.settleTerminalFailure(leaseId, pos, snap, "EXECUTION_FAILED", msg)
                checkNoStorageHandoff()
                if (proof is TurnCancellationSettlementProof.Unproven) throw RecoverableTurnInterruptionException("Terminal failure unproven: ${proof.detail}", terminalFailure)
                ackConfirmedNotesBestEffort(leaseId, snap, pos.boundary.frontier.revertClock, proof)
                if (proof is TurnCancellationSettlementProof.Written) publishLiveTurnErrorBestEffort(leaseId, pos.boundary.frontier.revertClock, TurnError(leaseId.value, "turn", "EXECUTION_FAILED", msg))
                else publishHeadBestEffort(storage.currentHead())
            }
        } else if (!retain && ownsClock && pos.execution.state is AgentState.ToolPending) {
            settlement.settleInterruptedOrdinaryTools(leaseId, pos)
            checkNoStorageHandoff()
        }
        checkNoStorageHandoff()
        stopRenewal()
        try {
            val phase = store.releaseAndWake(agentId, leaseId, stopSettled = false); release.released = true
            if (ownsClock) sealExactClockBestEffort(checkNotNull(live.turnClock), null, leaseId)
            if (phase == TurnReleasePhase.Active && (failure == null || terminalCommitted) && !release.parked && pos.execution.state is AgentState.Completed.Success && !isStorageHandoffObserved()) {
                release.completedNotified = true
                bestEffort("notifyTurnCompleted agent=${agentId.value}") { turnNotificationCallbacks?.onTurnCompleted(agentId, leaseId) }
            }
        } catch (_: TurnCancellingException) {
            checkNoStorageHandoff()
            val clock = live.turnClock ?: run { revokeSealedStreamBestEffort(leaseId); return@withRecoveryLease }
            withRecoveryLease(lease, timeSource, { store.heartbeatTurn(agentId, leaseId) }) { stopCancelRenewal ->
                val cancelledLive = (recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active)?.takeIf { it.leaseId == leaseId && it.turnClock == clock }
                    ?: throw TurnOwnershipLost(leaseId)
                val requested = cancelledLive.phase as? TurnPhase.Cancelling ?: throw TurnOwnershipLost(leaseId)
                settleBoundCancellation(leaseId, cancelledLive, requested.reason, handoff = false)
                checkNoStorageHandoff()
                stopCancelRenewal(); releaseStopSettledAndSeal(leaseId, clock, release)
            }
        } catch (_: TurnInvalidException) {}
        }
    private suspend fun settleBoundCancellation(leaseId: TurnLeaseId, turn: TurnState.Active, reason: TurnStopReason, handoff: Boolean) {
        val clock = turn.turnClock ?: throw TurnOwnershipLost(leaseId)
        val pos = readPositionRetryingDrift(); if (pos.boundary.frontier.turnClock != clock) throw TurnOwnershipLost(leaseId)
        companion.installCancellationHandoff(clock, leaseId, reason)
        val snap = recoveryOperation { store.listRawControlsWithVersion(agentId) }
        val revertClock = pos.boundary.frontier.revertClock; val failureReceipt = pos.boundary.frontier.turnFailureSourceId()
        val receiptIds = snap.entries.mapNotNullTo(mutableSetOf(failureReceipt)) {
            ((it as? QueuedControlEntry.Valid)?.control as? TurnControl.ProgressNote)?.takeIf { n -> n.targetRevertClock == revertClock }?.let { n -> "control:${n.commandId}" }
        }
        val committedIds = recoveryOperation { storage.findCommittedSourceEventIds(receiptIds, revertClock) }
        val proof = when {
            failureReceipt in committedIds -> TurnCancellationSettlementProof.AlreadySettled(pos.boundary.through.headIndex.coerceAtLeast(1L), committedIds)
            isCancellationSuccessWon(turn, pos) -> {
                val live = recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
                if (live?.leaseId != leaseId || live.turnClock != clock) throw TurnOwnershipLost(leaseId)
                TurnCancellationSettlementProof.SuccessWon
            }
            else -> settlement.settleCancellation(leaseId, turn, pos, snap, reason, handoff)
        }
        if (proof is TurnCancellationSettlementProof.Unproven) throw RecoverableTurnInterruptionException("Cancellation settlement unproven: ${proof.detail}")
        checkNoStorageHandoff()
        if (!recoveryOperation { companion.confirmCancellationDebtCleared(clock, proof) }) {
            throw RecoverableTurnInterruptionException("Durable cancellation debt not confirmed cleared for turnClock=${clock.value}.")
        }
        checkNoStorageHandoff()
        ackConfirmedNotesBestEffort(leaseId, snap, revertClock, proof)
        if (proof is TurnCancellationSettlementProof.Written) {
            val cancelled = reason == TurnStopReason.Cancelled
            publishLiveTurnErrorBestEffort(leaseId, revertClock, TurnError(leaseId.value, if (cancelled) "stop" else "fail_turn", if (cancelled) "CANCELLED" else "EXECUTION_FAILED", reason.settlementMessage()))
        } else publishHeadBestEffort(storage.currentHead())
    }
    private suspend fun releaseStopSettledAndSeal(leaseId: TurnLeaseId, clock: TurnClock, release: LeaseReleaseState) {
        checkNoStorageHandoff()
        try { store.releaseAndWake(agentId, leaseId, stopSettled = true); release.released = true; sealExactClockBestEffort(clock, null, leaseId) }
        catch (_: TurnInvalidException) {}
    }
    private suspend fun finishIdle(leaseId: TurnLeaseId, expectedControlsVersion: Long, release: LeaseReleaseState, onConfirmed: suspend () -> Unit): Boolean =
        guardedRelease(leaseId, release, { it }, { store.finishTurnIfIdle(agentId, leaseId, expectedControlsVersion, preserveSealedStream = false) }) { onConfirmed() }
    private suspend fun releaseActiveWithGuard(leaseId: TurnLeaseId, wakeEvenIfIdle: Boolean, release: LeaseReleaseState): TurnReleasePhase =
        guardedRelease(leaseId, release, { true }, { store.releaseAndWake(agentId, leaseId, stopSettled = false, wakeEvenIfIdle = wakeEvenIfIdle) })
    private suspend fun <T> guardedRelease(
        leaseId: TurnLeaseId, release: LeaseReleaseState, isReleased: (T) -> Boolean,
        attemptOp: suspend () -> T, onConfirmed: suspend (T) -> Unit = {},
    ): T {
        checkNoStorageHandoff()
        return withContext(NonCancellable) {
            checkNoStorageHandoff()
            val attempt = CompletableDeferred<Boolean>(); var confirmed = false; release.finishResult = attempt
            try {
                val result = try { attemptOp() }
                catch (_: TurnCancellingException) { throw TurnStopRequested() }
                catch (e: TurnInvalidException) { throw TurnOwnershipLost(leaseId).apply { initCause(e) } }
                if (isReleased(result)) { confirmed = true; release.released = true; attempt.complete(true); onConfirmed(result) }
                result
            } finally { if (!confirmed) { release.finishResult = null; attempt.complete(false) } }
        }
    }
    private suspend fun runStructuredHeartbeats(
        lease: TurnLease, initialMark: TimeMark, ownerDispatcher: CoroutineContext, worker: Deferred<Unit>, release: LeaseReleaseState,
    ) = supervisorScope {
        val leaseId = lease.leaseId; var currentLease = lease; var leaseMark = initialMark; var pendingAck: Deferred<Unit>? = null
        try {
            while (true) {
                val interval = (currentLease.ttlMs / 3L).coerceAtLeast(1L)
                val waitMs = (interval - leaseMark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)).coerceAtLeast(0L)
                if (waitMs > 0L) delay(waitMs) else currentCoroutineContext().ensureActive()
                val pendingFinish = release.finishResult
                if (worker.isCompleted || (pendingFinish != null && pendingFinish.isCompleted && pendingFinish.await())) break
                val lateMs = (leaseMark.elapsedNow().inWholeMilliseconds - interval).coerceAtLeast(0L); val attempt = timeSource.markNow()
                val refreshed = try { store.heartbeatTurn(agentId, leaseId) } catch (e: Exception) {
                    val callMs = attempt.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
                    if (e is CancellationException) currentCoroutineContext().ensureActive()
                    if (release.finishResult?.await() == true) break
                    worker.cancel(if (e is TurnInvalidException) TurnOwnershipLost(lateMs, callMs).apply { initCause(e) } else CancellationException("Turn heartbeat failed. (lateMs=$lateMs callMs=$callMs)", e))
                    break
                }
                currentLease = refreshed; leaseMark = attempt
                if (pendingFinish != null && pendingFinish.await()) break
                if (worker.isCompleted || release.finishResult?.let { it.isCompleted && it.await() } == true) break
                pendingAck?.let { prev ->
                    try { prev.await() } catch (e: Exception) {
                        if (e is CancellationException) currentCoroutineContext().ensureActive()
                        if (release.finishResult?.await() == true) break
                        worker.cancel(CancellationException("Turn heartbeat owner ack failed.", e)); break
                    }
                }
                pendingAck = async(ownerDispatcher) { }
            }
        } finally { pendingAck?.cancel() }
    }
    private suspend fun issueTurnClock(leaseId: TurnLeaseId, previousClock: TurnClock, proposal: TurnState.Active): Pair<TimelineHead, MainTrackFrontier> =
        storage.beginTurn(expectedTurnClock = previousClock) {
            val live = runBlocking { withTimeout(SYNC_OWNERSHIP_TIMEOUT_MS) { store.getTurnState(agentId) } } as? TurnState.Active
            if (live?.leaseId != leaseId || live.turnClock != proposal.turnClock) throw TurnOwnershipLost(leaseId)
            if (proposal.phase is TurnPhase.Cancelling) { if (live != proposal) throw TurnOwnershipLost(leaseId) }
            else if (live.phase is TurnPhase.Cancelling) throw TurnStopRequested()
        }
    private suspend fun readPositionRetryingDrift(): DurablePosition {
        repeat(MAX_POSITION_READ_RETRIES) { try { return recoveryOperation { storage.readDurablePosition() } } catch (_: PositionChanged) { currentCoroutineContext().ensureActive() } }
        throw RecoverableTurnInterruptionException("Durable position drifted repeatedly for agent=${agentId.value}.")
    }
    private suspend fun requireRunGenerationContinuous(operation: String) {
        if (!recoveryOperation { companion.checkRunGenerationContinuous() }) throw RecoverableTurnInterruptionException("Redis run generation continuity unproven before $operation for agent=${agentId.value}.")
    }
    private suspend fun requireCancellationDebtClear(boundary: ExecutionBoundary) = when (val debt = recoveryOperation { companion.inspectCancellationDebt(boundary) }) {
        TurnCancellationDebtStatus.Clear -> Unit
        is TurnCancellationDebtStatus.Pending -> throw RecoverableTurnInterruptionException("Durable cancellation debt pending for turnClock=${debt.turnClock.value} on agent=${agentId.value}.")
        TurnCancellationDebtStatus.Unproven -> throw RecoverableTurnInterruptionException("Durable cancellation debt status is unproven on agent=${agentId.value}.")
    }
    private suspend fun throwOwnershipOrStop(leaseId: TurnLeaseId): Nothing {
        val live = recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
        if (live?.leaseId == leaseId && live.phase is TurnPhase.Cancelling) throw TurnStopRequested()
        throw TurnOwnershipLost(leaseId)
    }
    private suspend fun sealExactClockBestEffort(clock: TurnClock, initialBoundary: ExecutionBoundary?, leaseId: TurnLeaseId) =
        bestEffort("seal PG turn clock=${clock.value} agent=${agentId.value} lease=$leaseId") {
            var target = initialBoundary?.takeIf { it.frontier.turnClock == clock && it.status == TurnStatus.Open } ?: storage.executionBoundary()
            var tries = 0
            while (tries++ < MAX_EXACT_SEAL_RETRIES) {
                if (target.frontier.turnClock != clock || target.status != TurnStatus.Open) break
                if (storage.sealTurnIfAt(target, TurnStatus.Parked)) { if (storage !is DynamicEventAgentStorage) publishHeadBestEffort(storage.currentHead()); break }
                target = storage.executionBoundary()
            }
        }
    private suspend fun ackConfirmedNotesBestEffort(leaseId: TurnLeaseId, snapshot: RawControlsSnapshot, revertClock: RevertClock, proof: TurnCancellationSettlementProof) {
        if (isStorageHandoffObserved()) return
        val ackable = when (proof) {
            is TurnCancellationSettlementProof.Written -> proof.ackableNoteSourceIds
            is TurnCancellationSettlementProof.AlreadySettled -> proof.ackableNoteSourceIds
            TurnCancellationSettlementProof.SuccessWon, is TurnCancellationSettlementProof.Unproven -> return
        }
        if (ackable.isEmpty()) return
        for ((idx, entry) in snapshot.entries.withIndex()) {
            if (isStorageHandoffObserved()) return
            val valid = entry as? QueuedControlEntry.Valid ?: continue; val note = valid.control as? TurnControl.ProgressNote ?: continue
            if (note.targetRevertClock != revertClock || "control:${note.commandId}" !in ackable) continue
            val ref = ControlEntryRef(snapshot.version, idx, valid)
            bestEffort("ack settled ProgressNote ${note.commandId} agent=${agentId.value}") {
                var target = ref; var tries = 0
                while (tries++ < MAX_NOTE_ACK_RETRIES) {
                    if (isStorageHandoffObserved()) return@bestEffort
                    if (store.ackControl(agentId, leaseId, target.rawToken, target.version, target.index)) break
                    target = ref.relocateIn(store.listRawControlsWithVersion(agentId)) ?: break
                }
            }
        }
    }
    private suspend fun publishHeadBestEffort(head: TimelineHead) {
        if (isStorageHandoffObserved()) return
        bestEffort("publish head $head agent=${agentId.value}") { store.publishHead(agentId, head) }
    }
    private suspend fun publishLiveTurnErrorBestEffort(leaseId: TurnLeaseId, revertClock: RevertClock, error: TurnError) {
        if (isStorageHandoffObserved()) return
        bestEffort("publish TurnError agent=${agentId.value}") { store.publishTurnError(agentId, error) }
        if (isStorageHandoffObserved()) return
        bestEffort("notify onTurnFailed agent=${agentId.value}") { turnNotificationCallbacks?.onTurnFailed(agentId, leaseId, revertClock, error) }
    }
    private suspend fun revokeSealedStreamBestEffort(leaseId: TurnLeaseId) {
        if (isStorageHandoffObserved()) return
        if (turnStreamSink != null) bestEffort("revoke sealed stream agent=${agentId.value} lease=$leaseId") { store.revokeSealedStream(agentId, expectedLeaseId = leaseId) }
    }
    private fun nextTurnClock(previous: TurnClock): TurnClock {
        check(previous.value < Long.MAX_VALUE) { "Agent ${agentId.value} turn clock is exhausted." }; return TurnClock(previous.value + 1L)
    }
    private fun canReserveUnboundResumingCancel(inherited: TurnState.Active, reason: TurnStopReason, pos: DurablePosition): Boolean {
        if (reason != TurnStopReason.Cancelled || inherited.workBoundary != null) return false
        val prev = pos.boundary.frontier.turnClock; val proposed = inherited.turnClock
        return (proposed == null || (prev.value < Long.MAX_VALUE && proposed == TurnClock(prev.value + 1L))) && pos.execution.state == AgentState.Resuming && !pos.paused
    }
}

private suspend fun isStorageHandoffObserved(): Boolean =
    currentCoroutineContext()[StorageHandoffObserver]?.observed == true

private suspend fun checkNoStorageHandoff() {
    if (isStorageHandoffObserved()) throw StorageHandoff()
}

internal fun Throwable?.containsStorageHandoff(): Boolean {
    if (this == null) return false
    val visited = HashSet<Throwable>()
    val queue = ArrayDeque<Throwable>()
    queue.add(this)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        if (!visited.add(current)) continue
        if (current is StorageHandoff) return true
        current.cause?.let(queue::add)
        for (suppressed in current.suppressed) queue.add(suppressed)
    }
    return false
}

private inline fun bestEffort(label: String, block: () -> Unit) {
    try { block() } catch (cancelled: CancellationException) { throw cancelled } catch (handoff: StorageHandoff) { throw handoff } catch (failure: Exception) {
        if (failure.containsStorageHandoff()) throw failure
        leaseLogger.warn(failure) { "Best-effort $label failed." }
    }
}
private fun DurablePosition.wakesParkedWithoutControls(): Boolean = execution.state.wakesWithoutControls(execution.stateCommit?.commitIndex, settings?.pausedThrough)
private fun DurablePosition.hasInterruptedWork(): Boolean = when (val phase = execution.state) {
    is AgentState.ToolPending -> true; is AgentState.AwaitPending -> phase.hasImmediateOutcome; else -> phase.canRequestLlm && !paused
}
private fun DurablePosition.canNormallyRelease(): Boolean = execution.state.canPark || execution.state == AgentState.Empty || paused
private fun DurablePosition.isParkedOutcome(): Boolean = execution.state is AgentState.AwaitPending || execution.state is AgentState.Completed.Failure || paused
internal fun TurnWorkBoundary.cancellationSuccessLowerBound(currentRevertClock: RevertClock): Long? = when {
    currentRevertClock == revertClock -> mainTrackIndex
    revertClock.value < Long.MAX_VALUE && currentRevertClock.value == revertClock.value + 1L -> revertedHeadIndex
    else -> null
}
private fun isCancellationSuccessWon(turn: TurnState.Active, pos: DurablePosition): Boolean =
    pos.execution.state is AgentState.Completed.Success &&
        turn.workBoundary?.cancellationSuccessLowerBound(pos.boundary.frontier.revertClock)?.let { bound -> (pos.execution.stateCommit?.commitIndex ?: return false) > bound } == true
private fun isAlreadyCommittedTerminalOrHandover(pos: DurablePosition, initial: MainTrackFrontier?): Boolean =
    initial != null && pos.boundary.frontier.revertClock == initial.revertClock && pos.boundary.frontier.mainTrackIndex > initial.mainTrackIndex && (pos.execution.state is AgentState.Completed || pos.paused)
private fun classifyOutcome(e: Throwable): TurnExecutionObservation.Outcome = when (e) {
    is StorageHandoff -> TurnExecutionObservation.Outcome.Interrupted
    is TurnStopRequested, is TurnCancellingException -> TurnExecutionObservation.Outcome.Cancelled
    is TurnOwnershipLost, is TurnInvalidException, is RecoverableTurnInterruptionException -> TurnExecutionObservation.Outcome.Interrupted
    is CancellationException -> TurnExecutionObservation.Outcome.Cancelled
    else -> TurnExecutionObservation.Outcome.Failure
}
private fun Throwable.isNonTerminalExit(): Boolean =
    this is CancellationException || containsStorageHandoff() || this is RecoverableTurnInterruptionException || this is InvalidTerminalHistory || this is TurnInvalidException ||
        this is TurnCancellingException || this is TurnAgentDeletedException || this is TurnErrorAlreadyCommittedException || this is AgentWriteDenied || isProviderWriteOwnershipLost()
private fun Throwable.diagnosticMessage(): String = message?.takeIf(String::isNotBlank) ?: this::class.simpleName ?: "Unknown failure"
