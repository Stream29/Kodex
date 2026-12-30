package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier

public class ContinuationDecision internal constructor(
    public val unconsumedResume: Resume?,
    public val hasUnanswered: Boolean = false,
    public val hasUndelivered: Boolean = false,
    public val unfinishedDispatch: Boolean = false,
    private val parked: Boolean = false,
    private val handover: HistoryPosition? = null,
) {
    public val waiting: Boolean get() = hasUnanswered || hasUndelivered
    public fun shouldPark(beforeInputsIndex: Long?): Boolean = parked && beforeInputsIndex == null
    public fun parkedSince(initialMainTrackIndex: Long): Boolean =
        parked && handover != null && handover.commitIndex > initialMainTrackIndex
}

/** Read durable evidence only. A missing provider or a cold bridge cannot prevent settlement. */
public expect suspend fun KodexAgentStorage.continuationAt(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    stateCommit: IndexedAgentCommit?,
): ContinuationDecision

public expect suspend fun KodexAgentStorage.hasActiveAcpContinuation(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
    externalSessionId: String,
): Boolean

public expect suspend fun KodexAgentStorage.interruptedContinuation(frontier: MainTrackFrontier): Continuation.Invalid?
public expect fun PendingRecord.settleInterrupted(message: String): AgentCommit?

public class CompactionFailure internal constructor(public val reason: String?, public val message: String)
public expect fun Throwable.failureMessage(): String
/** Bounded diagnostic for the terminal runtime warning only. */
public expect fun Throwable.responsesExitSummary(): String?
public expect fun Throwable.compactionFailure(): CompactionFailure
