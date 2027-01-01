package io.github.stream29.kodex.frontend.component.agent.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.ContextAxisItem
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextHoverFound
import io.github.stream29.kodex.agentstorage.contract.ContextHoverTarget
import io.github.stream29.kodex.agentstorage.contract.ContextRestrictedReason
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextSavedPrefix
import io.github.stream29.kodex.agentstorage.contract.ContextTextBody
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/**
 * Closed English-UI status and failure codes for the Context Inspection right-sidebar ViewModel.
 * Never exposes raw exception text, RPC transport errors, or storage implementation details.
 */
public enum class ContextInspectionAxisStatusCode {
    TimedOut,
    AccessDenied,
    AuthenticationExpired,
    AgentUnavailable,
    ProtocolIncompatible,
    GenerationChanged,
    LoadFailed,
}

/**
 * Opaque, non-persisted reference identity for one accepted full A68 directory baseline.
 *
 * Created freshly on initial directory establishment, `Full` acceptance, or switching to a
 * persistent SQLite candidate; inherited strictly across `Append` (including equal-head
 * revalidation) merged from the same accepted in-memory baseline. Uses reference identity only
 * and never links to prior directories or serializes to cache.
 */
public class ContextInspectionDirectoryBaseline

/**
 * Online-verified full A68 structure directory accepted for the currently open right-sidebar panel.
 *
 * [head] is retained strictly for internal same-generation comparison and hover binding;
 * [baselineToken] tracks whether incremental updates extended the same accepted in-memory baseline.
 * UI surfaces must never display `Through #<index>` or manual commit-number jump inputs.
 */
public data class ContextInspectionDirectory(
    public val agentId: AgentId,
    public val head: TimelineHead,
    public val meterId: String,
    public val savedPrefix: ContextSavedPrefix,
    public val cut: ContextCompactionCut?,
    public val items: List<ContextAxisItem>,
    public val baselineToken: ContextInspectionDirectoryBaseline = ContextInspectionDirectoryBaseline(),
)

/** Current A68 structure-axis lifecycle state for one materialized Agent. */
public sealed interface ContextInspectionAxisState {
    /** Panel has not opened yet or was closed (in-memory state released; SQLite cache untouched). */
    public data object Idle : ContextInspectionAxisState

    /** Agent has no committed history (`headIndex == 0`); commit `0` is never queried. */
    public data class NoCommittedHistory(
        public val revertClock: RevertClock,
    ) : ContextInspectionAxisState

    /** Explicit user-initiated axis read is in flight; [retainedDirectory] holds any same-clock prior view. */
    public data class Loading(
        public val retainedDirectory: ContextInspectionDirectory?,
    ) : ContextInspectionAxisState

    /** Complete online-verified directory ready for local axis geometry, zoom, pan, and hover. */
    public data class Ready(
        public val directory: ContextInspectionDirectory,
    ) : ContextInspectionAxisState

    /**
     * Window exceeded the 8,192-item display cap (directly from server or during incremental merge).
     * Never carries partial items or substitutes an older head for the new window.
     */
    public data class TooManyItems(
        public val head: TimelineHead,
        public val meterId: String,
        public val savedPrefix: ContextSavedPrefix,
        public val limit: Int,
        public val exceededDuringMerge: Boolean,
    ) : ContextInspectionAxisState

    /**
     * Axis read failed or was rejected. [retainedDirectory] is always `null` on auth, access,
     * protocol-upgrade, missing-agent, or generation-change failures. [retryable] is determined
     * before flattening the RPC error classification and governs local `Retry` eligibility.
     */
    public data class Failed(
        public val code: ContextInspectionAxisStatusCode,
        public val retainedDirectory: ContextInspectionDirectory?,
        public val retryable: Boolean,
    ) : ContextInspectionAxisState

    /** Cleared immediately by auth loss, revocation, upgrade, missing target, or revert-clock change. */
    public data class Cleared(
        public val code: ContextInspectionAxisStatusCode,
    ) : ContextInspectionAxisState
}

/** Safe category for one personal on-demand current workspace source entry (no paths or names). */
public enum class ContextInspectionSourceKind {
    Skill,
    AgentsMd,
}

/** Measurement status of one current workspace source entry. */
public sealed interface ContextInspectionSourceMeasure {
    public data class Measured(public val estimatedTokens: Long) : ContextInspectionSourceMeasure {
        init {
            require(estimatedTokens >= 0L) {
                "ContextInspectionSourceMeasure.Measured must be non-negative: $estimatedTokens."
            }
        }
    }

    public data class Restricted(public val reason: ContextRestrictedReason) : ContextInspectionSourceMeasure
}

/** Ordered structure metadata for one A73 current workspace source entry without text or paths. */
public data class ContextInspectionSourceItem(
    public val index: Int,
    public val kind: ContextInspectionSourceKind,
    public val measure: ContextInspectionSourceMeasure,
) {
    init {
        require(index >= 0) { "ContextInspectionSourceItem.index must be non-negative: $index." }
    }
}

/** Scan coverage reported for an A73 personal current-sources read. */
public enum class ContextInspectionSourceCoverage {
    Complete,
    Partial,
    Unavailable,
}

/** Closed safe issue codes explaining non-complete current-sources scans (never paths or IDs). */
public enum class ContextInspectionSourceIssue {
    WorkingDirectoryMissing,
    EnvironmentOffline,
    ScanTruncated,
    OptionalSourceFailed,
    MergeTailDropped,
    ProjectBudgetTruncated,
    SnapshotLimitReached,
}

/**
 * Ephemeral in-memory snapshot of personal on-demand A73 current workspace sources.
 * Never persisted to client SQLite and never exposes opaque RPC handles or raw paths.
 */
public data class ContextInspectionCurrentSourcesSnapshot(
    public val revision: Long,
    public val agentId: AgentId,
    public val revertClock: RevertClock,
    public val settingsPosition: HistoryPosition,
    public val runner: ContextRunnerKind,
    public val meterId: String,
    public val readAt: Instant,
    public val coverage: ContextInspectionSourceCoverage,
    public val issues: List<ContextInspectionSourceIssue>,
    public val items: List<ContextInspectionSourceItem>,
)

/** Ephemeral lifecycle state of personal on-demand A73 current workspace sources. */
public sealed interface ContextInspectionCurrentSourcesState {
    public data object NotLoaded : ContextInspectionCurrentSourcesState
    public data object Loading : ContextInspectionCurrentSourcesState
    public data class Ready(
        public val snapshot: ContextInspectionCurrentSourcesSnapshot,
    ) : ContextInspectionCurrentSourcesState
    public data class Unavailable(
        public val issues: List<ContextInspectionSourceIssue> = emptyList(),
    ) : ContextInspectionCurrentSourcesState
    public data object Expired : ContextInspectionCurrentSourcesState
    public data object AccessDenied : ContextInspectionCurrentSourcesState
    public data object Busy : ContextInspectionCurrentSourcesState
    public data class Failed(
        public val retryable: Boolean,
    ) : ContextInspectionCurrentSourcesState
}

/**
 * Atomic read-only state published by [ContextInspectionViewModel] for shared Web and TUI views.
 *
 * [mergeableCurrentSources] is non-null if and only if an unexpired A73 snapshot matches the
 * currently active A68 directory on `agentId`, `revertClock`, `settingsPosition`, `runner`,
 * `meterId`, and non-`Unavailable` coverage. [prefixRevision] advances strictly when A73 sources
 * are added, replaced, expired, or released (never on hover reads), allowing views to update the
 * prefix without re-reading A68 history.
 */
public data class ContextInspectionState(
    public val agentId: AgentId? = null,
    public val latestHead: TimelineHead? = null,
    public val axis: ContextInspectionAxisState = ContextInspectionAxisState.Idle,
    public val currentSources: ContextInspectionCurrentSourcesState = ContextInspectionCurrentSourcesState.NotLoaded,
    public val mergeableCurrentSources: ContextInspectionCurrentSourcesSnapshot? = null,
    public val prefixRevision: Long = 0L,
    public val isReadingPaused: Boolean = false,
    public val hasPendingUpdate: Boolean = false,
) {
    /** Currently displayable accepted A68 directory (ready or retained during follow/failure). */
    public val activeDirectory: ContextInspectionDirectory?
        get() = when (val current = axis) {
            is ContextInspectionAxisState.Ready -> current.directory
            is ContextInspectionAxisState.Loading -> current.retainedDirectory
            is ContextInspectionAxisState.Failed -> current.retainedDirectory
            ContextInspectionAxisState.Idle,
            is ContextInspectionAxisState.NoCommittedHistory,
            is ContextInspectionAxisState.TooManyItems,
            is ContextInspectionAxisState.Cleared,
            -> null
        }

    /** True iff the axis lane is in a locally retryable failure state. */
    public val canRetryAxis: Boolean
        get() = (axis as? ContextInspectionAxisState.Failed)?.retryable == true

    /** True iff the current-sources lane is in a locally retryable failure/unavailable state. */
    public val canRetryCurrentSources: Boolean
        get() = when (val sources = currentSources) {
            is ContextInspectionCurrentSourcesState.Unavailable,
            ContextInspectionCurrentSourcesState.Busy,
            -> true
            is ContextInspectionCurrentSourcesState.Failed -> sources.retryable
            ContextInspectionCurrentSourcesState.NotLoaded,
            ContextInspectionCurrentSourcesState.Loading,
            is ContextInspectionCurrentSourcesState.Ready,
            ContextInspectionCurrentSourcesState.Expired,
            ContextInspectionCurrentSourcesState.AccessDenied,
            -> false
        }
}

/** Result of one on-demand, non-persisted hover body read across A68 or A73 domains. */
public sealed interface ContextInspectionHoverResult {
    /** A68 history item or saved-setting hover payload. */
    public data class HistoryOrSetting(
        public val found: ContextHoverFound,
    ) : ContextInspectionHoverResult

    /** A73 current workspace source progressive UTF-16 text block or restricted reason. */
    public data class CurrentSource(
        public val snapshotRevision: Long,
        public val index: Int,
        public val body: ContextTextBody,
    ) : ContextInspectionHoverResult

    /** Target directory or snapshot was superseded, closed, or changed before/during read. */
    public data object StaleOrSuperseded : ContextInspectionHoverResult

    /** Temporary A73 snapshot expired or was evicted on the backend; prompt manual re-read. */
    public data object SnapshotUnavailable : ContextInspectionHoverResult

    /** A73 source item could not be read; does not invalidate an authorized A68 history axis. */
    public data object SourceUnavailable : ContextInspectionHoverResult

    /** Closed failure classification with explicit local retry eligibility (never raw exceptions). */
    public data class Failed(
        public val code: ContextInspectionAxisStatusCode,
        public val retryable: Boolean,
    ) : ContextInspectionHoverResult
}

/**
 * Agent-owned ViewModel for the Context Inspection right-sidebar tool.
 *
 * Stable for the owning [AgentViewModel]'s lifetime and closed with it. Reuses the Agent's live
 * binding, confirmed head, and shared client SQLite cache without independent listeners, polling,
 * offline direct display, body pre-fetching, hover simulation, or `Through`/index jump inputs.
 */
public interface ContextInspectionViewModel : AutoCloseable {
    public val state: StateFlow<ContextInspectionState>

    /**
     * Called when the Context Inspection panel becomes validly open and visible for this Agent.
     * Starts following the shared confirmed head and concurrently reads authorized current sources
     * on the first positive commit without offline direct display.
     */
    public fun openPanel(): Unit

    /**
     * Called when the Context Inspection panel closes, switches away, or loses content mount.
     * Cancels in-flight A68/A73 reads and releases in-memory directory, A73 snapshot, and hover
     * state without deleting qualified SQLite structure snapshots.
     */
    public fun closePanel(): Unit

    /**
     * Updates detail-reading pause state. Passing `true` pauses normal directory/source settlement
     * before replacing the displayed graph or cancelling hover; passing `false` resumes overview
     * follow and settles any pending normal result after identity verification. Hard failures never
     * wait for pause. [activeOverviewResume] is `true` only when the user actively returns to
     * overview (not system hover withdrawal or overlay/menu occlusion lift) and authorizes
     * rescanning expired A73 sources.
     */
    public fun setReadingPaused(paused: Boolean, activeOverviewResume: Boolean = false): Unit

    /** Explicit local `Retry` for the A68 axis lane at the Agent's latest confirmed head. */
    public fun retryAxis(): Unit

    /** Explicit local `Retry` for the A73 current-sources lane when retryable. */
    public fun retryCurrentSources(): Unit

    /**
     * Synchronously checks and expires any held A73 snapshot whose non-renewing 5-minute monotonic
     * TTL elapsed. Returns `true` iff an active snapshot expired on this call.
     */
    public fun expireCurrentSourcesIfNeeded(): Boolean

    /**
     * On-demand single-item, single-block A68 `context_hover` read bound strictly to [directory].
     * Callers must invoke this only after real pointer hover settles and valid left popup geometry
     * is mounted; never pre-fetches or persists body text.
     */
    public suspend fun readHistoryHover(
        directory: ContextInspectionDirectory,
        target: ContextHoverTarget,
        block: Int?,
    ): ContextInspectionHoverResult

    /**
     * On-demand single-item, single-block A73 current-source `read` bound strictly to
     * [snapshotRevision]. Never pre-fetches or persists body text.
     */
    public suspend fun readCurrentSourceHover(
        snapshotRevision: Long,
        index: Int,
        block: Int?,
    ): ContextInspectionHoverResult

    /** Cancels any in-flight A68 or A73 hover reads (leave, zoom, pan, relayout, occlusion, dismiss). */
    public fun cancelHoverReads(): Unit

    override fun close(): Unit
}

/** Shared inert fallback for test doubles or unbound [AgentViewModel] implementations. */
internal expect fun defaultUnavailableContextInspectionViewModel(): ContextInspectionViewModel
