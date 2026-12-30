package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow

internal class FrozenSwitchWindow(
    public val storage: KodexAgentStorage,
    public val frontier: MainTrackFrontier,
    public val replayThrough: Long,
    public val through: HistoryPosition,
    public val rows: List<IndexedAgentCommit>,
    public val continuation: IndexedContinuation<Continuation>?,
    public val settled: List<AgentCommit.CompletedTool>,
    public val prefixSource: AgentContextPrefixSource?,
    public val resume: Boolean = true,
    public val window: ModelWindow,
    public val resolvedPrevious: LlmConfig.Responses? = null,
) {
    // Part zero clears pending tools; the results occupy parts 1..n before settings.
    val handoffThrough: HistoryPosition = if (settled.isEmpty()) through else {
        check(replayThrough < Long.MAX_VALUE) { "Agent storage index is exhausted." }
        HistoryPosition(replayThrough + 1L, settled.size)
    }
}

/** Provider-local compatibility and context fit checks. No request or model call is made. */
internal interface SwitchCodec {
    suspend fun prepare(
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        frozen: FrozenSwitchWindow,
    ): SwitchCodec = this

    suspend fun revalidate() {}

    fun replacement(
        window: List<AgentCommit>,
        through: HistoryPosition,
        target: KodexAgentSettings,
        retainedItems: List<CompactionRetainedItem>,
    ): CompactionPoint? = null

    fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: Continuation,
        target: KodexAgentSettings,
    ): Boolean

    fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean

    fun preparedPlanOrNull(): SwitchWindowPlan? = null
}

/** Resolve a single switch window decision. Prepared codecs return their precomputed decision directly. */
internal fun SwitchCodec.switchPlan(
    source: KodexAgentSettings,
    target: KodexAgentSettings,
    window: List<AgentCommit>,
    through: HistoryPosition,
    continuation: Continuation?,
    retainedItems: List<CompactionRetainedItem> = emptyList(),
    continuationValidAfterSettlement: Boolean = true,
): SwitchWindowPlan {
    preparedPlanOrNull()?.let { return it }
    val reuse = continuation != null && continuationValidAfterSettlement &&
        canReuseContinuation(source, continuation, target)
    if (reuse) return SwitchWindowPlan(
        kind = SwitchWindowKind.ReuseContinuation,
        boundary = through,
    )
    if (canReplay(window, target)) return SwitchWindowPlan(
        kind = SwitchWindowKind.ReplayWindow,
        boundary = through,
    )
    val checkpoint = replacement(window, through, target, retainedItems)
        ?: pureHandoffCheckpoint(through)
    return SwitchWindowPlan(SwitchWindowKind.FreshWindow(checkpoint), through)
}

/** [SwitchWindowKind.FreshWindow] always carries a real checkpoint. */
internal sealed interface SwitchWindowKind {
    public data object ReuseContinuation : SwitchWindowKind
    public data object ReplayWindow : SwitchWindowKind
    public data class FreshWindow(public val checkpoint: CompactionPoint) : SwitchWindowKind
}

internal data class SwitchWindowPlan(
    public val kind: SwitchWindowKind,
    public val boundary: HistoryPosition,
) {
    val checkpoint: CompactionPoint? get() = (kind as? SwitchWindowKind.FreshWindow)?.checkpoint
    val reusesContinuation: Boolean get() = kind is SwitchWindowKind.ReuseContinuation

    fun buildCommits(
        target: KodexAgentSettings,
        continuation: Continuation?,
        resume: Boolean,
    ): List<AgentCommit> {
        return buildList {
            add(target)
            if (!reusesContinuation) {
                checkpoint?.let(::add)
                if (continuation != null) {
                    add(Continuation.Invalid(SwitchLlmInvalidationReason, (continuation as? Continuation.Acp)?.lastDispatchedCommitIndex))
                }
            }
            if (resume) add(Resume())
        }
    }
}

internal data class SwitchCommitPlan(
    public val commits: List<AgentCommit>,
    public val continuationReused: Boolean,
)

/** The caller supplies the active cursor from the frozen frontier, excluding invalid and legacy records. */
internal fun SwitchCodec.switchCommits(
    source: KodexAgentSettings,
    target: KodexAgentSettings,
    window: List<AgentCommit>,
    through: HistoryPosition,
    continuation: Continuation?,
    resume: Boolean,
    retainedItems: List<CompactionRetainedItem> = emptyList(),
    continuationValidAfterSettlement: Boolean = true,
): SwitchCommitPlan {
    val plan = switchPlan(source, target, window, through, continuation, retainedItems, continuationValidAfterSettlement)
    return SwitchCommitPlan(
        commits = plan.buildCommits(target, continuation, resume),
        continuationReused = plan.reusesContinuation,
    )
}

internal fun pureHandoffCheckpoint(
    through: HistoryPosition,
    retainedItems: List<CompactionRetainedItem> = emptyList(),
): CompactionPoint.Handoff = CompactionPoint.Handoff(through.commitIndex, through.partIndex, retainedItems)
