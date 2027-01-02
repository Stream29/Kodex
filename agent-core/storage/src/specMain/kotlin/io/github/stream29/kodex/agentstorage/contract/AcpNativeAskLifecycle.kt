package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition

/** Live call identity. Not a stored continuation, and not proof of delivery. */
public data class AcpNativeAskDispatchFence(
    public val revertClock: RevertClock,
    public val turnClock: TurnClock,
    public val externalSessionId: String,
    public val bridgeId: String,
    public val callId: String,
    public val attachmentGeneration: Long,
) {
    init {
        require(turnClock.value > 0L && attachmentGeneration > 0L)
        require(externalSessionId.isNotBlank() && bridgeId.isNotBlank() && callId.isNotBlank())
    }
}

public class AcpNativeAskFenceMismatchException(message: String) : IllegalStateException(message)

/** A resolved answer still blocks reuse until its exact delivery source has committed. */
public data class AcpQuestionObligations(
    public val through: HistoryPosition?,
    public val unanswered: Set<AskId>,
    public val undelivered: Set<AskId>,
) {
    init { require(unanswered.none { it in undelivered }) }
    public val clear: Boolean get() = unanswered.isEmpty() && undelivered.isEmpty()
}

public fun AskUserEntry.isPendingAcpNative(): Boolean =
    isPending && deliveryMode == AskUserDeliveryMode.SteerTurn && source is AskUserSource.AcpNative

public fun AskUserEntry.isPendingAcpNativeFor(externalSessionId: String): Boolean =
    isPendingAcpNative() && (source as AskUserSource.AcpNative).externalSessionId == externalSessionId

/** Only current-call unanswered native asks may be withdrawn. Never delete answers or CLI asks. */
public fun filterPendingAcpNativeAsks(
    entries: List<AskUserEntry>,
    externalSessionId: String,
): List<AskUserEntry>? =
    entries.filterNot { it.isPendingAcpNativeFor(externalSessionId) }.takeIf { it.size != entries.size }

/** A handed-over question remains answerable even after detaching K. */
public fun unbindAcpNativeAsks(
    entries: List<AskUserEntry>,
    externalSessionId: String,
): List<AskUserEntry>? {
    if (entries.none { it.isPendingAcpNativeFor(externalSessionId) }) return null
    return entries.map { if (it.isPendingAcpNativeFor(externalSessionId)) it.copy(source = null) else it }
}

public fun filterRetainedAsksOnRevert(entries: List<AskUserEntry>): List<AskUserEntry>? =
    entries.filterNot { it.isPending && (it.deliveryMode == AskUserDeliveryMode.SynchronousCli || it.isPendingAcpNative()) }
        .takeIf { it.size != entries.size }

/** Chosen under the agent lock from K and the real completion/withdrawal, never from a window. */
public sealed interface AcpNativeAskBatchEffect {
    public data object None : AcpNativeAskBatchEffect
    public data class Withdraw(public val externalSessionId: String) : AcpNativeAskBatchEffect
    public data class Unbind(public val externalSessionId: String) : AcpNativeAskBatchEffect
}

public fun applyAcpNativeAskBatchEffect(
    commits: List<AgentCommit>,
    effect: AcpNativeAskBatchEffect,
    latestEntries: List<AskUserEntry>,
): List<AgentCommit> {
    val index = commits.indexOfFirst { it is AskUserSnapshot }
    val entries = if (index < 0) latestEntries else (commits[index] as AskUserSnapshot).entries
    val changed = when (effect) {
        AcpNativeAskBatchEffect.None -> null
        is AcpNativeAskBatchEffect.Withdraw -> filterPendingAcpNativeAsks(entries, effect.externalSessionId)
        is AcpNativeAskBatchEffect.Unbind -> unbindAcpNativeAsks(entries, effect.externalSessionId)
    } ?: return commits
    val snapshot = AskUserSnapshot(changed)
    return if (index < 0) commits + snapshot else commits.toMutableList().apply { set(index, snapshot) }
}
