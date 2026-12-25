package io.github.stream29.kodex.frontend.component.history.viewmodel

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.WindowView
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.OrderedStreamingParts
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal val noLegacyStreamEvents: SharedFlow<AgentStreamEvent> =
    MutableSharedFlow<AgentStreamEvent>().asSharedFlow()

/** Unique known A51 stream binding `(leaseId, stream)`. */
internal data class StreamBinding(
    val leaseId: TurnLeaseId,
    val stream: TurnStream,
)

/** Verified A53 terminal proof for one sealed segment (`n = N`, `anchor < K <= H`). */
internal data class SealedTailProof(
    val finalOffset: ULong,
    val commitIndex: Long,
    val sealedThrough: Long,
)

internal sealed interface TurnStateSignal {
    data class ActiveStream(val binding: StreamBinding) : TurnStateSignal
    data object AmbiguousHint : TurnStateSignal
    data object ExplicitRevoke : TurnStateSignal
}

internal fun TurnState.toStreamSignal(): TurnStateSignal = when (this) {
    TurnState.NotActive -> TurnStateSignal.AmbiguousHint
    is TurnState.Active -> when (val currentPhase = phase) {
        is TurnPhase.RequestLlm -> {
            val stream = currentPhase.stream
            if (stream != null) TurnStateSignal.ActiveStream(StreamBinding(leaseId, stream))
            else TurnStateSignal.AmbiguousHint
        }
        TurnPhase.Running, TurnPhase.ExecuteTool -> TurnStateSignal.AmbiguousHint
        TurnPhase.Compacting, is TurnPhase.Cancelling -> TurnStateSignal.ExplicitRevoke
    }
}

/** Retirement cause recorded before clearing the slot; explicit revocation takes precedence. */
internal sealed interface StreamRetirement {
    data object Unexplained : StreamRetirement
    data class Replaced(val replacement: StreamBinding) : StreamRetirement
    data object ExplicitRevoke : StreamRetirement
    data object Expired : StreamRetirement
}

private fun mergeRetirement(
    existing: StreamRetirement?,
    incoming: StreamRetirement,
): StreamRetirement = when {
    existing == null -> incoming
    incoming is StreamRetirement.ExplicitRevoke -> incoming
    existing is StreamRetirement.ExplicitRevoke -> existing
    incoming is StreamRetirement.Expired -> incoming
    existing is StreamRetirement.Expired -> existing
    incoming is StreamRetirement.Replaced -> incoming
    else -> existing
}

internal class PreviewLifetime(
    @Volatile private var job: Job?,
    val binding: StreamBinding? = null,
) {
    @Volatile var retirement: StreamRetirement? = null
        private set

    @Volatile var sealed: SealedTailProof? = null
        private set

    val active: Boolean get() = job?.isActive == true

    fun recordSealed(proof: SealedTailProof) {
        if (active && sealed == null) sealed = proof
    }

    fun retire(reason: StreamRetirement, expireVisibility: Boolean = true) {
        retirement = mergeRetirement(retirement, reason)
        if (expireVisibility) job = null
    }

    fun expire() {
        job = null
    }
}

internal class HistoryPreview(
    val binding: StreamBinding,
    val output: HistoryStreamingOutput,
    val lifetime: PreviewLifetime,
    val sealed: SealedTailProof? = null,
) {
    val stream: TurnStream get() = binding.stream
    val effectiveSealed: SealedTailProof? get() = sealed ?: lifetime.sealed

    /** Shared acceptance and display predicate against the current generation and invalidating index. */
    fun isAllowedAt(generation: Long, lastInvalidatingIndex: Long): Boolean {
        if (!lifetime.active || stream.revertClock.value != generation) return false
        val proof = effectiveSealed
        return if (proof == null) {
            lastInvalidatingIndex <= stream.mainTrackIndex
        } else {
            lastInvalidatingIndex <= stream.mainTrackIndex ||
                lastInvalidatingIndex == proof.commitIndex ||
                lastInvalidatingIndex == proof.sealedThrough
        }
    }
}

internal class ExpiredReadToken(val stream: TurnStream)

internal class FreshReadToken

internal data class CalibrationDemand(
    val historyTarget: Long? = null,
    val localToolTarget: Long? = null,
    val freshRead: FreshReadToken? = null,
) {
    val knownTarget: Long? get() = maxOfNullable(historyTarget, localToolTarget)
    val isEmpty: Boolean get() = historyTarget == null && localToolTarget == null && freshRead == null

    fun merge(other: CalibrationDemand): CalibrationDemand = CalibrationDemand(
        historyTarget = maxOfNullable(historyTarget, other.historyTarget),
        localToolTarget = maxOfNullable(localToolTarget, other.localToolTarget),
        freshRead = other.freshRead ?: freshRead,
    )
}

internal class UrgentReadRequest(
    val generation: Long,
    val expired: ExpiredReadToken? = null,
    val calibration: CalibrationDemand? = null,
) {
    val isEmpty: Boolean get() = expired == null && (calibration == null || calibration.isEmpty)
}

internal data class PublishedOutputSnapshot(
    val binding: StreamBinding,
    val parts: List<HistoryStreamingPart>,
    val sealed: SealedTailProof?,
    val lifetimeActive: Boolean,
    val retirement: StreamRetirement?,
) {
    val stream: TurnStream get() = binding.stream
}

internal data class WindowCoverage(
    val generation: Long,
    val headIndex: Long,
    val newerCursor: Long?,
    val lastWindowInvalidatingIndex: Long,
    val authoritative: Boolean,
) {
    fun coversCommit(generation: Long, commitIndex: Long): Boolean =
        this.generation == generation &&
            authoritative &&
            newerCursor == null &&
            headIndex >= commitIndex &&
            lastWindowInvalidatingIndex >= commitIndex

    fun passedAnchor(generation: Long, anchor: Long): Boolean =
        this.generation == generation &&
            authoritative &&
            newerCursor == null &&
            lastWindowInvalidatingIndex > anchor
}

internal data class HandoffInput(
    val published: PublishedOutputSnapshot,
    val generation: Long,
    val followingLatest: Boolean,
    val hasExpiredStream: Boolean,
    val turnState: TurnState?,
    val coreInvalidatingIndex: Long,
    val corePendingCallIds: Set<String>?,
    val window: WindowCoverage?,
    val nextStreamSameBinding: Boolean,
    val alreadyCalibrated: Boolean,
    val blockedByFailure: Boolean,
    val existingFreshRead: FreshReadToken? = null,
)

internal sealed interface HandoffDecision {
    data object Release : HandoffDecision
    data class QueueWithoutHold(val demand: CalibrationDemand) : HandoffDecision
    data class Hold(val demand: CalibrationDemand) : HandoffDecision
}

internal fun isQualifyingReplacement(current: StreamBinding, incoming: StreamBinding): Boolean =
    incoming.leaseId == current.leaseId &&
        incoming.stream.revertClock == current.stream.revertClock &&
        incoming.stream.turnClock == current.stream.turnClock &&
        incoming.stream.mainTrackIndex > current.stream.mainTrackIndex

internal fun evaluateHandoff(input: HandoffInput): HandoffDecision {
    val pub = input.published
    if (input.nextStreamSameBinding) return HandoffDecision.Release
    if (pub.parts.isEmpty()) return HandoffDecision.Release
    if (!input.followingLatest || input.hasExpiredStream) return HandoffDecision.Release
    if (pub.stream.revertClock.value != input.generation) return HandoffDecision.Release

    val retirement = pub.retirement
    if (!pub.lifetimeActive && retirement == null) return HandoffDecision.Release
    val retirementAnchor: Long? = when (retirement) {
        StreamRetirement.ExplicitRevoke, StreamRetirement.Expired -> return HandoffDecision.Release
        is StreamRetirement.Replaced -> {
            if (!isQualifyingReplacement(pub.binding, retirement.replacement)) {
                return HandoffDecision.Release
            }
            retirement.replacement.stream.mainTrackIndex
        }
        StreamRetirement.Unexplained, null -> null
    }
    val turnAnchor: Long? = when (val signal = input.turnState?.toStreamSignal()) {
        TurnStateSignal.ExplicitRevoke -> return HandoffDecision.Release
        is TurnStateSignal.ActiveStream -> {
            if (signal.binding != pub.binding) {
                if (!isQualifyingReplacement(pub.binding, signal.binding)) {
                    return HandoffDecision.Release
                }
                signal.binding.stream.mainTrackIndex
            } else null
        }
        TurnStateSignal.AmbiguousHint -> {
            val active = input.turnState as? TurnState.Active
            if (active != null && active.leaseId != pub.binding.leaseId) {
                return HandoffDecision.Release
            }
            if (active?.turnClock != null && active.turnClock != pub.stream.turnClock) {
                return HandoffDecision.Release
            }
            null
        }
        null -> null
    }

    val anchor = pub.stream.mainTrackIndex
    val proof = pub.sealed
    val hasHistoryParts = pub.parts.any { !(it is HistoryStreamingPart.ToolCall && it.pendingTool) }
    val localToolCallIds = pub.parts.mapNotNull { part ->
        (part as? HistoryStreamingPart.ToolCall)?.takeIf { it.pendingTool }?.callId
    }
    val window = input.window
    val historyHandedOff = !hasHistoryParts || if (proof != null) {
        window?.coversCommit(input.generation, proof.commitIndex) == true
    } else {
        window?.passedAnchor(input.generation, anchor) == true
    }
    val pendingIds = input.corePendingCallIds
    val unhandedLocal = localToolCallIds.any { callId -> pendingIds == null || callId !in pendingIds }
    val corePastAnchor = input.coreInvalidatingIndex > anchor
    val replacingAnchor = turnAnchor ?: retirementAnchor
    val unexplainedRetired = retirement is StreamRetirement.Unexplained

    if (replacingAnchor == null && !corePastAnchor && !unexplainedRetired) {
        return HandoffDecision.Release
    }

    val historyTarget: Long? = if (historyHandedOff) {
        null
    } else if (proof != null) {
        proof.commitIndex
    } else {
        minOfNullable(
            minOfNullable(turnAnchor, retirementAnchor),
            input.coreInvalidatingIndex.takeIf { corePastAnchor },
        )
    }

    val localSuccessorAnchor: Long? = replacingAnchor ?: input.coreInvalidatingIndex.takeIf { corePastAnchor }
    val needLocal = unhandedLocal &&
        (localSuccessorAnchor == null || window?.coversCommit(input.generation, localSuccessorAnchor) != true)
    val localToolTarget: Long? = if (needLocal) localSuccessorAnchor else null

    if (historyHandedOff && !needLocal) return HandoffDecision.Release

    val requireFreshRead = historyTarget == null && localToolTarget == null
    val demand = CalibrationDemand(
        historyTarget = historyTarget,
        localToolTarget = localToolTarget,
        freshRead = if (requireFreshRead) input.existingFreshRead ?: FreshReadToken() else null,
    )
    if (input.alreadyCalibrated) return HandoffDecision.Release
    return if (input.blockedByFailure) {
        HandoffDecision.QueueWithoutHold(demand)
    } else {
        HandoffDecision.Hold(demand)
    }
}

internal fun WindowView.isAuthoritativeLatest(
    head: TimelineHead,
    generation: Long,
    previousHeadIndex: Long?,
    previousAuthoritative: Boolean,
    isTailOrNewer: Boolean,
    expectedAfterExclusive: Long? = null,
    requirePreviousAuthoritative: Boolean = true,
): Boolean {
    if (head.revertClock.value != generation) return false
    if (newer.cursorOrNull != null) return false
    if (head.headIndex == 0L) return true
    val scanned = scannedRange
    if (isTailOrNewer) {
        val after = expectedAfterExclusive ?: previousHeadIndex ?: return false
        if (after == head.headIndex) {
            return previousAuthoritative && previousHeadIndex == head.headIndex
        }
        if (scanned == null || scanned.lastInclusive != head.headIndex) return false
        return older.cursorOrNull != null ||
            ((!requirePreviousAuthoritative || previousAuthoritative) && scanned.firstInclusive == after + 1L)
    }
    return scanned != null && scanned.lastInclusive == head.headIndex
}

internal fun shouldYieldInFlightWindow(
    current: UrgentReadRequest?,
    preRead: UrgentReadRequest?,
    generation: Long,
    followingLatest: Boolean,
    isLoadOlder: Boolean,
    windowCoverage: WindowCoverage?,
    heldAnchor: Long?,
): Boolean {
    if (!followingLatest || current == null || current.generation != generation || current.isEmpty) return false
    if (isLoadOlder) return true
    if (current.expired != null && current.expired !== preRead?.expired) return true
    val cal = current.calibration ?: return false
    if (cal.isEmpty) return false
    val coverage = windowCoverage ?: return true
    val historyTarget = cal.historyTarget
    if (historyTarget != null) {
        return !coverage.coversCommit(generation, historyTarget)
    }
    val localTarget = cal.localToolTarget
    if (localTarget != null) {
        return !coverage.coversCommit(generation, localTarget)
    }
    val fresh = cal.freshRead
    if (fresh != null && fresh !== preRead?.calibration?.freshRead) {
        return heldAnchor == null || !coverage.passedAnchor(generation, heldAnchor)
    }
    return false
}

internal data class ReadPlanInput(
    val hasExpired410: Boolean,
    val hasFreshRead: Boolean,
    val knownTarget: Long?,
    val previousHeadIndex: Long?,
    val previousAuthoritative: Boolean,
    val currentHeadIndex: Long,
    val hasExpandedAcp: Boolean,
    val followingTail: Boolean,
    val probedTailHeadIndex: Long?,
    val probedCoversFreshRead: Boolean,
)

internal sealed interface ReadPlan {
    data object NoOp : ReadPlan
    data class FullLatest(val bypassSeed: Boolean) : ReadPlan
    data class Tail(val useProbedHead: Boolean) : ReadPlan
    data object ProbeThenTail : ReadPlan
}

internal fun selectReadPlan(input: ReadPlanInput): ReadPlan {
    if (input.hasExpired410) return ReadPlan.FullLatest(bypassSeed = true)
    val previous = input.previousHeadIndex
        ?: return ReadPlan.FullLatest(bypassSeed = input.hasFreshRead || input.knownTarget != null)
    if (!input.followingTail) return ReadPlan.NoOp
    val target = input.knownTarget
    val canUseProbedTail = input.previousAuthoritative &&
        input.probedTailHeadIndex != null &&
        input.probedTailHeadIndex > previous &&
        input.probedTailHeadIndex <= input.currentHeadIndex &&
        (!input.hasFreshRead || input.probedCoversFreshRead) &&
        (target == null || input.probedTailHeadIndex >= target)
    if (canUseProbedTail) return ReadPlan.Tail(useProbedHead = true)

    if (input.previousAuthoritative &&
        !input.hasFreshRead &&
        target != null &&
        input.currentHeadIndex >= target &&
        input.currentHeadIndex > previous
    ) {
        return ReadPlan.Tail(useProbedHead = false)
    }

    val needsFreshServerRead = input.hasFreshRead ||
        (target != null && (input.currentHeadIndex < target || input.currentHeadIndex == previous))
    if (needsFreshServerRead) {
        return if (input.hasExpandedAcp && input.previousAuthoritative) {
            ReadPlan.ProbeThenTail
        } else {
            ReadPlan.FullLatest(bypassSeed = true)
        }
    }

    return if (input.currentHeadIndex <= previous) {
        ReadPlan.NoOp
    } else {
        ReadPlan.Tail(useProbedHead = false)
    }
}

internal data class UrgentSettlement(
    val remaining: UrgentReadRequest?,
    val notCaughtUp: Boolean,
    val reason: String? = null,
)

internal fun settleUrgentRead(
    current: UrgentReadRequest?,
    ticket: UrgentReadRequest?,
    generation: Long,
    isFullLatest: Boolean,
    isNavigationInstall: Boolean,
    isProbeSameHead: Boolean,
    coverage: WindowCoverage?,
    rawLastInvalidatingIndex: Long?,
    previousWindowInvalidatingIndex: Long = 0L,
    satisfiedFreshRead: FreshReadToken? = ticket?.calibration?.freshRead,
): UrgentSettlement {
    if (current == null || current.generation != generation) {
        return UrgentSettlement(remaining = null, notCaughtUp = false)
    }
    val nextExpired = if (
        (isFullLatest || isNavigationInstall) &&
        ticket?.expired != null &&
        current.expired === ticket.expired
    ) {
        null
    } else {
        current.expired
    }
    val cal = current.calibration
    if (cal == null || cal.isEmpty) {
        val next = UrgentReadRequest(generation, expired = nextExpired, calibration = null)
        return UrgentSettlement(remaining = next.takeUnless { it.isEmpty }, notCaughtUp = false)
    }

    if (isProbeSameHead) {
        val nextFresh = if (
            satisfiedFreshRead != null &&
            cal.freshRead === satisfiedFreshRead
        ) {
            null
        } else {
            cal.freshRead
        }
        val nextCal = CalibrationDemand(
            historyTarget = cal.historyTarget,
            localToolTarget = cal.localToolTarget,
            freshRead = nextFresh,
        ).takeUnless { it.isEmpty }
        val known = cal.knownTarget
        val ticketKnown = ticket?.calibration?.knownTarget
        val reason = when {
            known != null && rawLastInvalidatingIndex != null && rawLastInvalidatingIndex < previousWindowInvalidatingIndex ->
                "History window main-track index $rawLastInvalidatingIndex regressed below $previousWindowInvalidatingIndex."
            known != null && coverage != null && coverage.headIndex >= known && (rawLastInvalidatingIndex ?: 0L) < known ->
                "History window main-track index ${rawLastInvalidatingIndex ?: 0L} contradicts target $known."
            known != null && ticketKnown != null && known <= ticketKnown &&
                (coverage == null || coverage.headIndex < known) ->
                "History window head ${coverage?.headIndex} did not reach target $known."
            else -> null
        }
        val next = UrgentReadRequest(generation, expired = nextExpired, calibration = nextCal)
        return UrgentSettlement(
            remaining = next.takeUnless { it.isEmpty },
            notCaughtUp = reason != null,
            reason = reason,
        )
    }

    val nextFresh = if (
        satisfiedFreshRead != null &&
        cal.freshRead === satisfiedFreshRead &&
        coverage?.authoritative == true
    ) {
        null
    } else {
        cal.freshRead
    }

    val validCoverage = coverage?.takeIf {
        it.generation == generation &&
            it.authoritative &&
            it.newerCursor == null
    }
    val regressed = rawLastInvalidatingIndex != null &&
        rawLastInvalidatingIndex < previousWindowInvalidatingIndex

    fun settleTarget(target: Long?, ticketTarget: Long?): Pair<Long?, String?> {
        if (target == null) return null to null
        if (validCoverage == null) {
            return if (ticketTarget != null && target <= ticketTarget) {
                target to "History window is not an authoritative latest page."
            } else {
                target to null
            }
        }
        if (regressed) {
            return target to "History window main-track index $rawLastInvalidatingIndex regressed below $previousWindowInvalidatingIndex."
        }
        if (rawLastInvalidatingIndex != null && rawLastInvalidatingIndex > validCoverage.headIndex) {
            return target to "History window main-track index $rawLastInvalidatingIndex exceeds head ${validCoverage.headIndex}."
        }
        if (validCoverage.headIndex < target) {
            val reason = if (ticketTarget != null && target <= ticketTarget) {
                "History window head ${validCoverage.headIndex} did not reach target $target."
            } else null
            return target to reason
        }
        val inv = rawLastInvalidatingIndex ?: 0L
        if (inv < target) {
            return target to "History window main-track index $inv contradicts target $target."
        }
        return null to null
    }

    val (nextHistory, historyReason) = settleTarget(cal.historyTarget, ticket?.calibration?.historyTarget)
    val (nextLocal, localReason) = settleTarget(cal.localToolTarget, ticket?.calibration?.localToolTarget)
    val nextCal = CalibrationDemand(
        historyTarget = nextHistory,
        localToolTarget = nextLocal,
        freshRead = nextFresh,
    ).takeUnless { it.isEmpty }
    val reason = historyReason ?: localReason
    val next = UrgentReadRequest(generation, expired = nextExpired, calibration = nextCal)
    return UrgentSettlement(
        remaining = next.takeUnless { it.isEmpty },
        notCaughtUp = reason != null,
        reason = reason,
    )
}

private fun minOfNullable(a: Long?, b: Long?): Long? = when {
    a == null -> b
    b == null -> a
    else -> minOf(a, b)
}

private fun maxOfNullable(a: Long?, b: Long?): Long? = when {
    a == null -> b
    b == null -> a
    else -> maxOf(a, b)
}

/** Projects only parts not yet taken over by the authoritative window or `Core.state.pending`. */
internal fun HistoryStreamingOutput.withoutHandedOff(
    historyHandedOff: Boolean,
    pendingCallIds: Set<String>?,
): HistoryStreamingOutput? {
    if (!historyHandedOff && pendingCallIds.isNullOrEmpty()) return this
    val remaining = parts.filterNot { part ->
        if (part is HistoryStreamingPart.ToolCall && part.pendingTool) {
            pendingCallIds != null && part.callId in pendingCallIds
        } else {
            historyHandedOff
        }
    }
    return when {
        remaining.isEmpty() -> null
        remaining.size == parts.size -> this
        else -> copy(parts = remaining)
    }
}

/** The serial reader owns delivery; history generations only sample it, never consume it. */
internal class HistoryPreviewSlot(private val wake: () -> Unit) {
    private val candidate = MutableStateFlow<HistoryPreview?>(null)
    @Volatile private var activeBinding: StreamBinding? = null
    @Volatile private var currentLifetime: PreviewLifetime? = null
    @Volatile private var lastInvalidatingIndex: Long = 0L
    @Volatile private var lastHandedOffBinding: StreamBinding? = null

    fun bind(binding: StreamBinding) {
        activeBinding = binding
    }

    fun updateInvalidatingIndex(index: Long) {
        if (index > lastInvalidatingIndex) lastInvalidatingIndex = index
    }

    fun resetGeneration() {
        lastInvalidatingIndex = 0L
        lastHandedOffBinding = null
        currentLifetime?.retire(StreamRetirement.ExplicitRevoke)
        currentLifetime = null
        val previous = candidate.value
        previous?.lifetime?.retire(StreamRetirement.ExplicitRevoke)
        candidate.value = null
        wake()
    }

    fun markHandedOff(binding: StreamBinding) {
        lastHandedOffBinding = binding
        val previous = candidate.value
        if (previous?.binding == binding) {
            previous.lifetime.expire()
            candidate.value = null
            wake()
        }
    }

    fun needsVerification(binding: StreamBinding): Boolean =
        lastInvalidatingIndex > binding.stream.mainTrackIndex && lastHandedOffBinding != binding

    fun publish(
        binding: StreamBinding,
        output: HistoryStreamingOutput,
        visibility: Job,
        sealed: SealedTailProof? = null,
    ) {
        if (activeBinding != binding) return
        val previous = candidate.value
        val lifetime = previous
            ?.takeIf { it.binding == binding && it.lifetime.active }
            ?.lifetime
            ?: PreviewLifetime(visibility, binding)
        if (!lifetime.active) return
        if (sealed != null) lifetime.recordSealed(sealed)
        currentLifetime = lifetime
        candidate.value = HistoryPreview(binding, output, lifetime, sealed)
        wake()
    }

    fun revoke(
        binding: StreamBinding?,
        reason: StreamRetirement = StreamRetirement.ExplicitRevoke,
    ) {
        if (binding == null || activeBinding == binding) activeBinding = null
        val lifetime = currentLifetime
        if (lifetime != null && (binding == null || lifetime.binding == binding)) {
            lifetime.retire(reason)
        }
        val previous = candidate.value ?: return
        if (binding != null && previous.binding != binding) return
        previous.lifetime.retire(reason)
        candidate.value = null
        wake()
    }

    fun recordRetirement(binding: StreamBinding, reason: StreamRetirement) {
        val lifetime = currentLifetime
        if (lifetime?.binding == binding) {
            lifetime.retire(reason, expireVisibility = false)
        }
        val previous = candidate.value
        if (previous?.binding == binding) {
            previous.lifetime.retire(reason, expireVisibility = false)
        }
        wake()
    }

    fun expire(stream: TurnStream) {
        if (activeBinding?.stream == stream) activeBinding = null
        val lifetime = currentLifetime
        if (lifetime?.binding?.stream == stream) {
            lifetime.retire(StreamRetirement.Expired)
        }
        val previous = candidate.value ?: return
        if (previous.stream != stream) return
        // Invalidate even an older accepted snapshot before another stream can replace the slot.
        previous.lifetime.retire(StreamRetirement.Expired)
        candidate.value = null
        wake()
    }

    fun clear() {
        activeBinding = null
        lastHandedOffBinding = null
        currentLifetime?.retire(StreamRetirement.ExplicitRevoke)
        currentLifetime = null
        val previous = candidate.value
        previous?.lifetime?.retire(StreamRetirement.ExplicitRevoke)
        candidate.value = null
        wake()
    }

    fun read(
        accepted: HistoryPreview?,
        generation: Long,
        lastInvalidatingIndex: Long,
    ): HistoryPreview? {
        updateInvalidatingIndex(lastInvalidatingIndex)
        val retained = accepted?.takeIf { it.lifetime.active && it.stream.revertClock.value == generation }
        val next = candidate.value ?: return retained
        if (next === retained) return retained
        return if (next.lifetime.active && next.stream.revertClock.value == generation) next else retained
    }
}

private class AmbiguityCounter(@Volatile var value: Long = 0L)

/** Resume the same flow at the first unapplied offset; never join payload from different flows. */
internal suspend fun HistoryStreamingSource.collectOutput(
    isRetryableFailure: (Throwable) -> Boolean,
    previews: HistoryPreviewSlot,
    onExpired: (TurnStream) -> Unit,
): Nothing = coroutineScope {
    val visibility = currentCoroutineContext().job
    var currentBinding: StreamBinding? = null
    var endedBinding: StreamBinding? = null
    var readerJob: Job? = null
    val ambiguitySeq = AmbiguityCounter()

    fun stopReader() {
        readerJob?.cancel()
        readerJob = null
    }

    fun startReader(binding: StreamBinding) {
        stopReader()
        currentBinding = binding
        previews.bind(binding)
        readerJob = launch {
            drainBinding(
                binding = binding,
                visibility = visibility,
                isRetryableFailure = isRetryableFailure,
                previews = previews,
                onExpired = onExpired,
                currentAmbiguitySeq = { ambiguitySeq.value },
                onFinishedOrRejected = { ended ->
                    if (currentBinding == binding) {
                        endedBinding = ended
                        currentBinding = null
                    }
                },
            )
        }
    }

    try {
        turnState.collect { state ->
            val active = currentBinding
            when (val signal = state.toStreamSignal()) {
                is TurnStateSignal.ActiveStream -> {
                    val incoming = signal.binding
                    if (incoming == active || incoming == endedBinding) return@collect
                    stopReader()
                    previews.revoke(active, StreamRetirement.Replaced(incoming))
                    endedBinding = null
                    startReader(incoming)
                }
                TurnStateSignal.AmbiguousHint -> {
                    val activeState = state as? TurnState.Active
                    val owner = active ?: endedBinding ?: return@collect
                    val leaseChanged = activeState != null && activeState.leaseId != owner.leaseId
                    val turnChanged = activeState?.turnClock != null && activeState.turnClock != owner.stream.turnClock
                    if (leaseChanged || turnChanged) {
                        stopReader()
                        previews.revoke(owner, StreamRetirement.ExplicitRevoke)
                        endedBinding = null
                        currentBinding = null
                        return@collect
                    }
                    if (active != null) ambiguitySeq.value++
                }
                TurnStateSignal.ExplicitRevoke -> {
                    stopReader()
                    previews.revoke(active, StreamRetirement.ExplicitRevoke)
                    endedBinding = null
                    currentBinding = null
                }
            }
        }
    } finally {
        stopReader()
    }
}

private class FinishedFrameReceived(val proof: SealedTailProof) : Exception()

private sealed interface SealedTailVerification {
    data class Verified(val proof: SealedTailProof) : SealedTailVerification
    data object Expired : SealedTailVerification
    data object UnexplainedRetired : SealedTailVerification
    data object ExplicitRevoke : SealedTailVerification
}

private suspend fun HistoryStreamingSource.drainBinding(
    binding: StreamBinding,
    visibility: Job,
    isRetryableFailure: (Throwable) -> Boolean,
    previews: HistoryPreviewSlot,
    onExpired: (TurnStream) -> Unit,
    currentAmbiguitySeq: () -> Long,
    onFinishedOrRejected: (StreamBinding) -> Unit,
) {
    val stream = binding.stream
    val partsFolder = StreamingPartFolder()
    var nextOffset = 0uL
    var retryDelayMillis = InitialStreamRetryDelayMillis
    val identity = stream.streamingCursor()
    while (true) {
        val requested = identity.copy(offset = nextOffset)
        val handshakeHintSeq = currentAmbiguitySeq()
        var greeted = false
        try {
            observe(requested).collect { frame ->
                val position = frame.cursor
                if (position.copy(offset = 0uL) != identity) return@collect
                when (frame) {
                    is StreamingContentFrame.Snapshot -> {
                        if (greeted || position != requested) throw InvalidHistoryStreamFrame()
                        greeted = true
                    }
                    is StreamingContentFrame.Deltas -> {
                        if (!greeted) throw InvalidHistoryStreamFrame()
                        // Resume a forward gap only after progress. A repeated gap at the requested cursor is invalid.
                        if (position.offset > nextOffset && nextOffset > requested.offset) throw ReplayGap()
                        if (position.offset > nextOffset) throw InvalidHistoryStreamFrame()
                        val overlap = nextOffset - position.offset
                        if (overlap >= frame.deltas.size.toULong()) return@collect
                        var changed = false
                        for (i in overlap.toInt() until frame.deltas.size) {
                            if (partsFolder.apply(frame.deltas[i])) changed = true
                            nextOffset++
                        }
                        retryDelayMillis = InitialStreamRetryDelayMillis
                        if (changed) {
                            previews.publish(binding, HistoryStreamingOutput(stream, partsFolder.snapshot()), visibility)
                        }
                    }
                    is StreamingContentFrame.Finished -> {
                        if (!greeted ||
                            position.offset != nextOffset ||
                            frame.commitIndex <= stream.mainTrackIndex ||
                            frame.sealedThrough < frame.commitIndex
                        ) throw InvalidHistoryStreamFrame()
                        throw FinishedFrameReceived(
                            SealedTailProof(position.offset, frame.commitIndex, frame.sealedThrough),
                        )
                    }
                }
            }
        } catch (received: FinishedFrameReceived) {
            val stateNow = turnState.value
            val signalNow = stateNow.toStreamSignal()
            val ambiguousNow = when (signalNow) {
                is TurnStateSignal.ActiveStream -> signalNow.binding != binding
                TurnStateSignal.AmbiguousHint,
                TurnStateSignal.ExplicitRevoke,
                -> true
            }
            val verification = if (previews.needsVerification(binding) &&
                (currentAmbiguitySeq() > handshakeHintSeq || ambiguousNow)
            ) {
                verifySealedTail(
                    binding = binding,
                    expectedCursor = identity.copy(offset = nextOffset),
                    isRetryableFailure = isRetryableFailure,
                )
            } else {
                SealedTailVerification.Verified(received.proof)
            }
            when (verification) {
                SealedTailVerification.Expired -> {
                    previews.expire(stream)
                    onExpired(stream)
                    onFinishedOrRejected(binding)
                    return
                }
                SealedTailVerification.UnexplainedRetired -> {
                    previews.revoke(binding, StreamRetirement.Unexplained)
                    onFinishedOrRejected(binding)
                    return
                }
                SealedTailVerification.ExplicitRevoke -> {
                    previews.revoke(binding, StreamRetirement.ExplicitRevoke)
                    onFinishedOrRejected(binding)
                    return
                }
                is SealedTailVerification.Verified -> {
                    currentCoroutineContext().ensureActive()
                    previews.publish(
                        binding,
                        HistoryStreamingOutput(stream, partsFolder.snapshot()),
                        visibility,
                        verification.proof,
                    )
                    onFinishedOrRejected(binding)
                    return
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (isStreamNotRetained(failure)) {
                previews.expire(stream)
                onExpired(stream)
                onFinishedOrRejected(binding)
                return
            }
            if (isRetiredStreamFailure(failure)) {
                previews.revoke(binding, StreamRetirement.Unexplained)
                onFinishedOrRejected(binding)
                return
            }
            if (failure !is ReplayGap && !isRetryableFailure(failure)) {
                previews.recordRetirement(binding, StreamRetirement.ExplicitRevoke)
                reportFailure(failure)
                onFinishedOrRejected(binding)
                return
            }
        }
        delay(retryDelayMillis)
        retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(MaxStreamRetryDelayMillis)
    }
}

private suspend fun HistoryStreamingSource.verifySealedTail(
    binding: StreamBinding,
    expectedCursor: StreamingCursor,
    isRetryableFailure: (Throwable) -> Boolean,
): SealedTailVerification {
    val identity = binding.stream.streamingCursor()
    var retryDelayMillis = InitialStreamRetryDelayMillis
    while (true) {
        var greeted = false
        var verified: SealedTailProof? = null
        try {
            observe(expectedCursor).collect { frame ->
                val position = frame.cursor
                if (position.copy(offset = 0uL) != identity) return@collect
                when (frame) {
                    is StreamingContentFrame.Snapshot -> {
                        if (greeted || position != expectedCursor) throw InvalidHistoryStreamFrame()
                        greeted = true
                    }
                    is StreamingContentFrame.Deltas -> throw InvalidHistoryStreamFrame()
                    is StreamingContentFrame.Finished -> {
                        if (!greeted ||
                            position.offset != expectedCursor.offset ||
                            frame.commitIndex <= binding.stream.mainTrackIndex ||
                            frame.sealedThrough < frame.commitIndex
                        ) throw InvalidHistoryStreamFrame()
                        verified = SealedTailProof(position.offset, frame.commitIndex, frame.sealedThrough)
                    }
                }
            }
            val proof = verified
            if (proof != null) return SealedTailVerification.Verified(proof)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (isStreamNotRetained(failure)) {
                return SealedTailVerification.Expired
            }
            if (isRetiredStreamFailure(failure)) {
                return SealedTailVerification.UnexplainedRetired
            }
            if (failure is InvalidHistoryStreamFrame) {
                return SealedTailVerification.ExplicitRevoke
            }
            if (!isRetryableFailure(failure)) {
                reportFailure(failure)
                return SealedTailVerification.ExplicitRevoke
            }
        }
        delay(retryDelayMillis)
        retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(MaxStreamRetryDelayMillis)
    }
}

private const val InitialStreamRetryDelayMillis: Long = 250L
private const val MaxStreamRetryDelayMillis: Long = 15_000L

internal class StreamingPartFolder {
    private class Slot(
        var open: Boolean = true,
        val pendingTool: Boolean = false,
        var part: HistoryStreamingPart? = null,
        var pending: CharSequence? = null,
    )

    private val slots = linkedMapOf<UInt, Slot>()
    private var nextPart = 0u

    /** Applies one unread delta and returns whether it contributed payload to its part. */
    fun apply(delta: StreamingDelta): Boolean = when (delta) {
        is StreamingDelta.PartStarted -> {
            if (delta.partIndex != nextPart) throw InvalidHistoryStreamFrame()
            nextPart++
            slots[delta.partIndex] = Slot(pendingTool = delta.pendingTool)
            false
        }
        is StreamingDelta.PartEnded -> {
            val slot = slots[delta.partIndex] ?: throw InvalidHistoryStreamFrame()
            if (!slot.open) throw InvalidHistoryStreamFrame()
            if (slot.part == null) slots.remove(delta.partIndex) else slot.open = false
            false
        }
        is StreamingDelta.ReasoningDelta,
        is StreamingDelta.MessageDelta,
        is StreamingDelta.ToolCallDelta,
            -> applyPayload(delta)
    }

    /** Freezes ordered parts for a completed batch and clears staged fragments. */
    fun snapshot(): OrderedStreamingParts {
        val orderedParts = buildList {
            for (slot in slots.values) {
                val part = slot.part ?: continue
                val committed = slot.commitPending(part)
                slot.part = committed
                add(committed)
            }
        }
        return OrderedStreamingParts(orderedParts)
    }

    private fun applyPayload(delta: StreamingDelta): Boolean {
        val slot = slots[delta.partIndex] ?: throw InvalidHistoryStreamFrame()
        if (!slot.open) throw InvalidHistoryStreamFrame()
        val current = slot.part
        if (current == null) {
            slot.part = delta.firstPart(slot.pendingTool)
            return true
        }
        val fragment = when (delta) {
            is StreamingDelta.ReasoningDelta -> {
                if (current !is HistoryStreamingPart.Reasoning) throw InvalidHistoryStreamFrame()
                delta.text
            }
            is StreamingDelta.MessageDelta -> {
                val message = current as? HistoryStreamingPart.Message
                if (message == null || message.phase != delta.phase) throw InvalidHistoryStreamFrame()
                delta.text
            }
            is StreamingDelta.ToolCallDelta -> {
                val tool = current as? HistoryStreamingPart.ToolCall
                if (tool == null || tool.callId != delta.callId || tool.toolName != delta.toolName) {
                    throw InvalidHistoryStreamFrame()
                }
                delta.argsDelta
            }
            is StreamingDelta.PartStarted, is StreamingDelta.PartEnded -> throw InvalidHistoryStreamFrame()
        }
        if (fragment.isNotEmpty()) slot.stage(current, fragment)
        return true
    }

    private fun StreamingDelta.firstPart(pendingTool: Boolean): HistoryStreamingPart = when (this) {
        is StreamingDelta.ReasoningDelta -> HistoryStreamingPart.Reasoning(partIndex, text)
        is StreamingDelta.MessageDelta -> HistoryStreamingPart.Message(partIndex, phase, text)
        is StreamingDelta.ToolCallDelta ->
            HistoryStreamingPart.ToolCall(partIndex, callId, toolName, argsDelta, pendingTool = pendingTool)
        is StreamingDelta.PartStarted, is StreamingDelta.PartEnded -> throw InvalidHistoryStreamFrame()
    }

    private fun Slot.stage(current: HistoryStreamingPart, fragment: String) {
        val staged = pending
        val stagedContent: CharSequence = when (staged) {
            null -> fragment
            is StringBuilder -> staged.append(fragment)
            else -> {
                val base = current.content()
                StringBuilder(base.length + staged.length + fragment.length)
                    .append(base)
                    .append(staged)
                    .append(fragment)
            }
        }
        pending = stagedContent
    }

    private fun Slot.commitPending(current: HistoryStreamingPart): HistoryStreamingPart {
        val staged = pending ?: return current
        val content = if (staged is StringBuilder) {
            staged.toString()
        } else {
            val base = current.content()
            if (base.isEmpty()) staged.toString() else base + staged
        }
        pending = null
        return when (current) {
            is HistoryStreamingPart.Reasoning -> current.copy(text = content)
            is HistoryStreamingPart.Message -> current.copy(text = content)
            is HistoryStreamingPart.ToolCall -> current.copy(args = content)
        }
    }
}

private fun HistoryStreamingPart.content(): String = when (this) {
    is HistoryStreamingPart.Reasoning -> text
    is HistoryStreamingPart.Message -> text
    is HistoryStreamingPart.ToolCall -> args
}

private class ReplayGap : Exception("History stream skipped an offset during replay.")
internal class InvalidHistoryStreamFrame : Exception("History stream returned an invalid frame for the current output cursor.")
