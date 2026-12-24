package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import kotlin.time.Instant

/** Assigns fresh thread, turn, and initial window identities for an initialized or forked history. */
public expect fun KodexAgentSettings.withFreshHistoryIdentity(): KodexAgentSettings

public expect suspend fun MutableKodexAgentStorage.initialize(initialSettings: KodexAgentSettings): RevertClock

public expect suspend fun KodexAgentStorage.activeMessageWindowAt(
    index: Long,
    expectedRevertClock: RevertClock? = null,
): List<AgentCommit>

public data class IndexedContinuation<out C : Continuation>(
    public val commitIndex: Long,
    public val partIndex: Int,
    public val cursor: C,
) {
    init { require(commitIndex > 0L && partIndex >= 0 && cursor !is Continuation.Invalid) }
}

public expect suspend fun KodexAgentStorage.latestActiveContinuationWithIndex(
    revertClock: Long,
    throughIndex: Long,
): IndexedContinuation<Continuation>?

public expect suspend fun KodexAgentStorage.modelWindowAt(
    index: Long,
    expectedRevertClock: RevertClock,
    after: IndexedContinuation<Continuation>? = null,
): List<IndexedAgentCommit>

public expect suspend fun MutableKodexAgentStorage.appendCompaction(
    expected: MainTrackFrontier,
    output: CompactionPoint,
    timestamp: Instant,
    nextWindowId: String,
    previousSettings: KodexAgentSettings,
    continuation: Continuation? = null,
): Long

public val List<AgentCommit>.selectsRetention: Boolean get() = any { it is CompactionPoint }
