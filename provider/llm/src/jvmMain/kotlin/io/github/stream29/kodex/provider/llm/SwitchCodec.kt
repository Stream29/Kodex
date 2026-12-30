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
) {
    // Only a non-empty settlement pins the exact replay head under the append lock.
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
    unchanged: Boolean = false,
): SwitchWindowPlan {
    if (unchanged) return SwitchWindowPlan(
        kind = SwitchWindowKind.Unchanged,
        boundary = through,
        progressability = SwitchProgressability.Progressable("Normalized user configuration unchanged."),
    )
    preparedPlanOrNull()?.let { return it }
    val reuse = continuation != null && continuationValidAfterSettlement &&
        canReuseContinuation(source, continuation, target)
    if (reuse) return SwitchWindowPlan(
        kind = SwitchWindowKind.ReuseContinuation,
        boundary = through,
        progressability = SwitchProgressability.Progressable("Continuation cursor reused."),
    )
    if (canReplay(window, target)) return SwitchWindowPlan(
        kind = SwitchWindowKind.ReplayWindow,
        boundary = through,
        progressability = SwitchProgressability.Progressable("Window replay passed codec checks."),
    )
    val checkpoint = replacement(window, through, target, retainedItems)
    return if (checkpoint != null) {
        SwitchWindowPlan(
            kind = SwitchWindowKind.FreshWindow(checkpoint),
            boundary = through,
            progressability = SwitchProgressability.Unknown(
                "Unprepared replacement checkpoint was not verified for progressability.",
            ),
        )
    } else {
        SwitchWindowPlan(
            kind = SwitchWindowKind.ReplayWindow,
            boundary = through,
            progressability = SwitchProgressability.Blocked(
                "Incompatible window cannot be replaced without a prepared checkpoint.",
            ),
        )
    }
}

/** Orthogonal window transition outcome. [FreshWindow] always carries a real checkpoint. */
internal sealed interface SwitchWindowKind {
    public data object Unchanged : SwitchWindowKind
    public data object ReuseContinuation : SwitchWindowKind
    public data object ReplayWindow : SwitchWindowKind
    public data class FreshWindow(public val checkpoint: CompactionPoint) : SwitchWindowKind
}

/** Orthogonal progressability outcome independent from whether configuration/window changes land locally. */
internal sealed interface SwitchProgressability {
    /** A legal first request exists for the known goal (zero-step or verified finite read-back). */
    public data class Progressable(public val detail: String) : SwitchProgressability

    /** No evaluated legal request can satisfy the target constraints or dispatch requirements. */
    public data class Blocked(public val reason: String) : SwitchProgressability

    /** Evidence (goal, prefix, history expansion, or capability) is insufficient to prove progressability. */
    public data class Unknown(public val reason: String) : SwitchProgressability
}

internal data class SwitchWindowPlan(
    public val kind: SwitchWindowKind,
    public val boundary: HistoryPosition,
    public val progressability: SwitchProgressability = SwitchProgressability.Unknown("Progressability not evaluated."),
) {
    val checkpoint: CompactionPoint? get() = (kind as? SwitchWindowKind.FreshWindow)?.checkpoint
    val reusesContinuation: Boolean get() = kind is SwitchWindowKind.ReuseContinuation
    val isUnchanged: Boolean get() = kind is SwitchWindowKind.Unchanged
    val isBlocked: Boolean get() = progressability is SwitchProgressability.Blocked

    fun buildCommits(
        target: KodexAgentSettings,
        continuation: Continuation?,
        resume: Boolean,
    ): List<AgentCommit> {
        if (kind is SwitchWindowKind.Unchanged) return emptyList()
        val reuse = kind is SwitchWindowKind.ReuseContinuation
        return buildList {
            add(target)
            if (!reuse) {
                checkpoint?.let(::add)
                if (continuation != null) {
                    add(Continuation.Invalid(SwitchLlmInvalidationReason, (continuation as? Continuation.Acp)?.lastDispatchedCommitIndex))
                }
            }
            if (resume) add(Resume())
        }
    }

    fun withInvalidatedContinuation(boundary: HistoryPosition = this.boundary): SwitchWindowPlan =
        if (kind !is SwitchWindowKind.ReuseContinuation) this
        else copy(
            kind = SwitchWindowKind.ReplayWindow,
            boundary = boundary,
            progressability = SwitchProgressability.Unknown(
                "Continuation invalidated before write; cold-start replay required.",
            ),
        )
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
