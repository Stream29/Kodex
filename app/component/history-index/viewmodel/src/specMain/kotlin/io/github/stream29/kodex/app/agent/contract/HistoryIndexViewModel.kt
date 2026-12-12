package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.PlanCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/** Default revert/fork capability flow used by callers and fakes that do not gate on runner kind. */
public expect fun defaultHistoryIndexCanRevertAndForkState(): StateFlow<Boolean>

/** Default load-failure flow used by callers and fakes without recoverable scan failure state. */
public expect fun defaultHistoryIndexLoadFailureState(): StateFlow<HistoryIndexLoadFailure?>

/** Recoverable failure of the latest sparse index scan or older-page read. */
public data class HistoryIndexLoadFailure(
    public val message: String,
    public val cause: Throwable? = null,
    public val isOlderPage: Boolean = false,
) {
    init {
        require(message.isNotBlank()) { "A history index failure message must not be blank." }
    }
}

/**
 * Oldest-first snapshot of one captured Agent's sparse index timeline. Indexes are actual stored
 * positions, not offsets or a contiguous range. Initial index-zero compaction is omitted.
 * [generation] equals the production index cache nonce (equality only, never ordering);
 * nonce-less local fixtures use a local generation advanced on destructive rescans.
 * Append retains generation. A renderer may follow the newest row until the user scrolls away,
 * and resume following on reaching the end; this viewport preference is not business state.
 */
public data class HistoryIndexWindow(
    public val generation: Long,
    public val entries: List<HistoryIndexEntry>,
    /**
     * Local render/read invalidation only, not a backend nonce or history command credential.
     * Changes on replacement scans, including equal indexes with an unchanged production nonce.
     * Renderer discards old interaction requests on this change.
     */
    public val revision: Long = 0,
) {
    /** Distinct group indexes used by the existing lazy renderers. */
    public val indexes: List<Int> = entries.map(HistoryIndexEntry::index).distinct()

    public fun entryAtOrNull(index: Int, ordinal: Int? = null): HistoryIndexEntry? =
        entriesAt(index).firstOrNull { ordinal == null || it.ordinal == ordinal }

    public fun entriesAt(index: Int): List<HistoryIndexEntry> =
        positions[index]?.let { entries.subList(it.first, it.last + 1) }.orEmpty()

    public fun positionOf(index: Int, ordinal: Int): Int? = positions[index]?.let { range ->
        val offset = entriesAt(index).binarySearchBy(ordinal) { it.ordinal }
        if (offset < 0) null else range.first + offset
    }

    private val positions: Map<Int, IntRange> = buildMap {
        val rows = this@HistoryIndexWindow.entries
        var start = 0
        while (start < rows.size) {
            val index = rows[start].index
            var end = start + 1
            while (end < rows.size && rows[end].index == index) end++
            put(index, start until end)
            start = end
        }
    }
}

/** Exact entry classification; renderer uses the corresponding message/tool title in hover. */
public enum class HistoryIndexEntryKind {
    CompactionPoint, UserMessage, AssistantCommentary, AssistantFinal,
    DeveloperMessage, AgentMessage, RequestUserInput, PlanUpdate, TurnAborted, ScheduleEvent,
}

/**
 * Full renderer-neutral hover. Text is trimmed, blank content becomes `[empty]`, image/encrypted
 * content uses placeholders, and secret answers are hidden. Plan detail includes explanation and
 * every step. [requestUserInput] is the original answered [StableAskUserEvent] for the shared pure
 * visual projection: that renderer must also hide secret answers.
 * [plan] carries typed plan data without requiring a renderer to parse terminal decoration.
 */
public data class HistoryIndexEntryDetail(
    public val kind: HistoryIndexEntryKind,
    public val content: String,
    public val requestUserInput: StableAskUserEvent? = null,
    public val plan: PlanCommit? = null,
    public val titleOverride: String? = null,
)

/**
 * One exact row: render graph plus summary, detail, and optional message timestamp.
 * Compaction summary is `Context compacted`; message summaries concatenate text plus `[image]`
 * or `[encrypted content]` placeholders. Request-user-input uses all question texts, not answers.
 * Plan summary selects the last non-pending step, otherwise the first step. Summaries
 * trim/collapse whitespace and use `[empty]` if blank.
 */
public data class HistoryIndexEntry(
    public val index: Int,
    public val kind: HistoryIndexEntryKind,
    public val summary: String,
    public val detail: HistoryIndexEntryDetail = HistoryIndexEntryDetail(kind, summary),
    public val timestamp: Instant? = null,
    /** Present only on a committed subagent creation row; not derived from the summary. */
    public val createdChildAgentId: AgentId? = null,
    public val editableUserText: String? = null,
    public val ordinal: Int = 0,
)

/** Text content only, preserving whitespace and segment boundaries without separators. */
public expect fun StableUserMessage.editableHistoryText(): String?

/**
 * Borrowed lightweight ports bound to ONE captured Agent, not an Application/Agent service locator.
 * All source operations retain their existing errors and caller cancellation; the component
 * cancels its waiters, never the RPC client, timeline, Session, or source owner.
 * Implementations use the owner's serialized interaction context for synchronous commands.
 */
public interface HistoryIndexDependencies {
    /** Ascending sparse queries and exact reads; no store, mutations, or history commands. */
    public val storage: KodexAgentStorage
    /** Authoritative atomic head; null for pre-v0.15 adapters. */
    public val head: StateFlow<TimelineHead>? get() = null
    /** Increments on recovery of the same Agent binding. */
    public val recoverySignal: StateFlow<Long>? get() = null
    /** When false, defer automatic retries until the core is ready. */
    public val coreReady: StateFlow<Boolean>? get() = null
    /** Classifies temporary read failures; local adapters do not retry by default. */
    public val isRetryableFailure: (Throwable) -> Boolean get() = { false }
    /** Index timeline's own latest position; -1 means empty. */
    public val latestIndex: StateFlow<Int>
    /**
     * Production must supply the index timeline's observed nonce. Null is only for local fixtures:
     * local fallback generation is NOT an RPC/backend nonce. No nonce is generated by the browser.
     */
    public val cacheNonce: StateFlow<Long>?
    /**
     * True while the captured Agent is externally writing. On observed true->false, a tail not advancing
     * triggers replacement rescan even at the same index. Other Agent state is not required.
     */
    public val externalWrite: StateFlow<Boolean>
    /** Whether this binding supports Revert / Edit / Fork, independent of current runtime availability. */
    public val canRevertAndFork: StateFlow<Boolean>
        get() = defaultHistoryIndexCanRevertAndForkState()
    /**
     * Synchronously request complete History viewport positioning on the captured Agent.
     * No selected-Agent lookup, revert, fork, new RPC, or run/resume. Called only after exact
     * generation/index admission; delivery does not guarantee the History has finished scrolling.
     * @throws CancellationException if delivery is cancelled.
     * @throws Exception if the host's scroll request fails.
     */
    public fun requestScrollToStorageIndex(index: Int): Unit
    /** v0.15 hosts forward both coordinates to History. */
    public fun requestScrollToStorageRow(index: Int, ordinal: Int): Unit = requestScrollToStorageIndex(index)
}

/**
 * Single sparse-window authority, held as a stable Agent child. Renderer unmount releases its
 * read handles, NOT this shared VM. Close child before releasing borrowed Agent timeline owners.
 * Synchronous lifecycle/commands run on the owner's interaction dispatcher.
 */
public interface HistoryIndexViewModel : AutoCloseable {
    /** Sparse oldest-first projection. Initial empty value is not proof that scanning succeeded. */
    public val window: StateFlow<HistoryIndexWindow>
    /** Recoverable failure of the latest index scan or older-page load; null when healthy. */
    public val loadFailure: StateFlow<HistoryIndexLoadFailure?>
        get() = defaultHistoryIndexLoadFailureState()
    /** Whether this binding supports Revert / Edit / Fork, independent of current runtime availability. */
    public val canRevertAndFork: StateFlow<Boolean>
        get() = defaultHistoryIndexCanRevertAndForkState()
    /** False after close or owner cancellation; retained window is no longer actionable. */
    public val isActive: Boolean
    /** False for closed, removed index, destructive scan in flight, or differing nonce/generation. */
    public fun contains(generation: Long, index: Int): Boolean

    /**
     * Notifies the view model that the row at [index] under [generation] is visible, triggering
     * older-page prefetch when near the top of the currently loaded window.
     */
    public fun onRowVisible(generation: Long, index: Int): Unit {}

    /**
     * Check out means scroll only. Returns false without delivery if closed/stale/removed; true
     * means the narrow captured-Agent port was called, not backend mutation or scroll completion.
     * Never re-resolves a latest selected Agent or substitutes a newer generation/index.
     * @throws CancellationException if synchronous port delivery is cancelled.
     * @throws Exception if synchronous port delivery fails.
     */
    public fun checkOut(generation: Long, index: Int): Boolean
    public fun checkOut(generation: Long, index: Int, ordinal: Int): Boolean =
        window.value.entryAtOrNull(index, ordinal) != null && checkOut(generation, index)
    /** Retries the failed index scan or older-page load without tearing down live subscriptions. */
    public fun retry(): Unit {}
    /** Idempotently cancel child jobs only; never closes borrowed sources. */
    override fun close(): Unit
}
