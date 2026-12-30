package io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.frontend.component.history.viewmodel.HistoryProjectionPort
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.agent.toRequestUserInputDetail
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/** Default revert/fork capability flow used by callers and fakes that do not gate on runner kind. */
public expect fun defaultHistoryIndexCanRevertAndForkState(): StateFlow<Boolean>

/**
 * Read-only display snapshot combining the current sparse window and queue-head load failure.
 *
 * Read fields synchronously from [HistoryIndexViewModel.display]'s current value or a single
 * emission. To observe only one field without unrelated updates, use
 * `display.map { it.window }.distinctUntilChanged()` or
 * `display.map { it.loadFailure }.distinctUntilChanged()` (including the initial `null`).
 * Attach `onSubscription` to [HistoryIndexViewModel.display] before selecting fields.
 *
 * @property loadFailure Recoverable failure at the head of the pending queue; `null` when healthy.
 */
public interface HistoryIndexDisplay {
    public val window: HistoryIndexWindow
    public val loadFailure: HistoryIndexLoadFailure?
        get() = null
}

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
 * positions, not offsets or a contiguous range.
 * [generation] equals the captured head's revert clock.
 * Append retains generation. A renderer may follow the newest row until the user scrolls away,
 * and resume following on reaching the end; this viewport preference is not business state.
 */
public data class HistoryIndexWindow(
    public val generation: Long,
    public val entries: List<HistoryIndexEntry>,
    /**
     * Local render/read invalidation only, not a history command credential.
     * Changes on replacement scans, including replacements at the same index.
     * Renderer discards old interaction requests on this change.
     */
    public val revision: Long = 0,
) {
    private val groupedEntries: HistoryIndexWindowEntries = historyIndexWindowEntries(entries)

    /** Distinct group indexes used by the existing lazy renderers. */
    public val indexes: List<Long>
        get() = groupedEntries.indexes

    public fun entryAtOrNull(index: Long, partIndex: Int? = null): HistoryIndexEntry? =
        groupedEntries.entryAtOrNull(index, partIndex)

    public fun entriesAt(index: Long): List<HistoryIndexEntry> =
        groupedEntries.entriesAt(index)

    public fun positionOf(index: Long, partIndex: Int): Int? =
        groupedEntries.positionOf(index, partIndex)
}

/** Private grouped query view backing [HistoryIndexWindow] without exposing persistent collections. */
internal interface HistoryIndexWindowEntries {
    /** Distinct commit indexes in oldest-first display order. */
    val indexes: List<Long>

    /** Returns the contiguous group for [index], or an empty list when absent. */
    fun entriesAt(index: Long): List<HistoryIndexEntry>

    /**
     * Returns the first entry at [index] when [partIndex] is `null`, or the entry matching [partIndex].
     *
     * @return The matching entry, or `null` when the group or part is absent.
     */
    fun entryAtOrNull(index: Long, partIndex: Int?): HistoryIndexEntry?

    /**
     * Returns the flat row position for ([index], [partIndex]).
     *
     * @return The zero-based window position, or `null` when the group or part is absent.
     */
    fun positionOf(index: Long, partIndex: Int): Int?
}

/** Reuses a grouped [entries] view directly, or builds one once from an ordered plain [List]. */
internal expect fun historyIndexWindowEntries(entries: List<HistoryIndexEntry>): HistoryIndexWindowEntries

/** Exact entry classification; renderer uses the corresponding message/tool title in hover. */
public enum class HistoryIndexEntryKind {
    CompactionPoint, UserMessage, AssistantCommentary, AssistantFinal,
    DeveloperMessage, AgentMessage, ProgressNote, FailureNotice, CompactionRejected, RequestUserInput, TurnAborted, ScheduleEvent,
}

/**
 * Full renderer-neutral hover detail. General text is trimmed and blank content becomes `[empty]`,
 * image/encrypted content uses placeholders, and secret answers are hidden. For
 * [HistoryIndexEntryKind.TurnAborted] without extra detail, [content] is the empty string `""`
 * (without `[empty]` fallback); non-empty abort detail trims only trailing whitespace, preserving
 * leading indentation and internal line breaks.
 *
 * When constructed with an explicit [content] string (even empty or alongside [requestUserInput]),
 * that explicit string always takes precedence. When created internally from a non-null
 * [StableAskUserEvent], [content] is formatted on demand from that event without caching,
 * re-reading storage, or holding a ViewModel reference. When [requestUserInput] is non-null,
 * structured form rows still take precedence over [content] in renderers.
 *
 * [component2] and [copy] with a defaulted `content` parameter read [content]. [equals] compares
 * [kind], [titleOverride], and [requestUserInput] first and skips formatting when both instances
 * derive from events; [hashCode] includes [content] only when [requestUserInput] is `null`, so
 * mixed explicit/derived equal instances share a hash code. [toString] preserves the full format
 * when [requestUserInput] is `null` and omits formatted text (printing `askId` only) otherwise.
 *
 * @property requestUserInput Original answered [StableAskUserEvent] for the shared pure visual
 *   projection (which must also hide secret answers), or `null` when this detail is not backed by
 *   an answered form event.
 * @property titleOverride Replacement hover title, or `null` to use the default title for [kind].
 */
public class HistoryIndexEntryDetail {
    public val kind: HistoryIndexEntryKind
    private val explicitContent: String?
    public val requestUserInput: StableAskUserEvent?
    public val titleOverride: String?

    public val content: String
        get() = explicitContent ?: checkNotNull(requestUserInput).toRequestUserInputDetail()

    public constructor(
        kind: HistoryIndexEntryKind,
        content: String,
        requestUserInput: StableAskUserEvent? = null,
        titleOverride: String? = null,
    ) {
        this.kind = kind
        this.explicitContent = content
        this.requestUserInput = requestUserInput
        this.titleOverride = titleOverride
    }

    internal constructor(
        kind: HistoryIndexEntryKind,
        requestUserInput: StableAskUserEvent,
        titleOverride: String? = null,
    ) {
        this.kind = kind
        this.explicitContent = null
        this.requestUserInput = requestUserInput
        this.titleOverride = titleOverride
    }

    public operator fun component1(): HistoryIndexEntryKind = kind
    public operator fun component2(): String = content
    public operator fun component3(): StableAskUserEvent? = requestUserInput
    public operator fun component4(): String? = titleOverride

    public fun copy(
        kind: HistoryIndexEntryKind = this.kind,
        content: String = this.content,
        requestUserInput: StableAskUserEvent? = this.requestUserInput,
        titleOverride: String? = this.titleOverride,
    ): HistoryIndexEntryDetail = HistoryIndexEntryDetail(kind, content, requestUserInput, titleOverride)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HistoryIndexEntryDetail) return false
        if (kind != other.kind || titleOverride != other.titleOverride || requestUserInput != other.requestUserInput) {
            return false
        }
        if (explicitContent == null && other.explicitContent == null) return true
        return content == other.content
    }

    override fun hashCode(): Int {
        var result = kind.hashCode()
        result = 31 * result + (titleOverride?.hashCode() ?: 0)
        result = 31 * result + (requestUserInput?.hashCode() ?: 0)
        if (requestUserInput == null) {
            result = 31 * result + content.hashCode()
        }
        return result
    }

    override fun toString(): String {
        val event = requestUserInput
        return if (event == null) {
            "HistoryIndexEntryDetail(kind=$kind, content=$content, requestUserInput=null, titleOverride=$titleOverride)"
        } else {
            "HistoryIndexEntryDetail(kind=$kind, titleOverride=$titleOverride, askId=${event.askId.value})"
        }
    }
}

/**
 * One exact row: render graph plus summary, detail, and optional message timestamp.
 * Compaction summary is `Context compacted`; message summaries concatenate text plus `[image]`
 * or `[encrypted content]` placeholders. Request-user-input uses all question texts, not answers.
 * Summaries trim/collapse whitespace and use `[empty]` if blank.
 */
public data class HistoryIndexEntry(
    public val index: Long,
    public val kind: HistoryIndexEntryKind,
    public val summary: String,
    public val detail: HistoryIndexEntryDetail = HistoryIndexEntryDetail(kind, summary),
    public val timestamp: Instant? = null,
    /** Present only on a committed subagent creation row; not derived from the summary. */
    public val createdChildAgentId: AgentId? = null,
    public val editableUserText: String? = null,
    public val partIndex: Int = 0,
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
    public val projection: HistoryProjectionPort
    /** Increments on recovery of the same Agent binding. */
    public val recoverySignal: StateFlow<Long>? get() = null
    /** When false, defer automatic retries until the core is ready. */
    public val coreReady: StateFlow<Boolean>? get() = null
    /** Classifies temporary read failures; local adapters do not retry by default. */
    public val isRetryableFailure: (Throwable) -> Boolean get() = { false }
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
    public fun requestScrollToStorageIndex(index: Long): Unit
    /** Forward the selected commit and part to History. */
    public fun requestScrollToStorageRow(index: Long, partIndex: Int): Unit = requestScrollToStorageIndex(index)
}

/**
 * Single sparse-window authority, held as a stable Agent child. Renderer unmount releases its
 * read handles, NOT this shared VM. Close child before releasing borrowed Agent timeline owners.
 * Synchronous lifecycle/commands run on the owner's interaction dispatcher.
 */
public interface HistoryIndexViewModel : AutoCloseable {
    /**
     * Combined oldest-first sparse window and queue-head recoverable load failure.
     *
     * Initial empty window is not proof that scanning succeeded. Read fields synchronously from
     * `display.value` or a single emission. To observe only one field without unrelated updates,
     * use `display.map { it.window }.distinctUntilChanged()` or
     * `display.map { it.loadFailure }.distinctUntilChanged()` (including the initial `null`).
     * Attach `onSubscription` to this native [StateFlow] before selecting fields.
     */
    public val display: StateFlow<HistoryIndexDisplay>
    /** Whether this binding supports Revert / Edit / Fork, independent of current runtime availability. */
    public val canRevertAndFork: StateFlow<Boolean>
        get() = defaultHistoryIndexCanRevertAndForkState()
    /** False after close or owner cancellation; retained window is no longer actionable. */
    public val isActive: Boolean
    /**
     * Synchronously reads the current entry for [generation], [index], and [partIndex] without I/O.
     *
     * Defaults to checking [contains] and then calling [HistoryIndexWindow.entryAtOrNull] on
     * `display.value.window` for compatibility with existing implementations.
     *
     * @param partIndex Exact part index to match; `null` selects the first entry of the group at [index].
     * @return The matching entry when active and current; `null` if closed, stale, invalid, or absent.
     */
    public fun currentEntryOrNull(generation: Long, index: Long, partIndex: Int?): HistoryIndexEntry? =
        if (contains(generation, index)) display.value.window.entryAtOrNull(index, partIndex) else null

    /** False for closed, removed index or a different generation. */
    public fun contains(generation: Long, index: Long): Boolean

    /**
     * Notifies the view model that the row at [index] under [generation] is visible, triggering
     * older-page prefetch when near the top of the currently loaded window.
     */
    public fun onRowVisible(generation: Long, index: Long): Unit {}

    /**
     * Check out means scroll only. Returns false without delivery if closed/stale/removed; true
     * means the narrow captured-Agent port was called, not backend mutation or scroll completion.
     * Never re-resolves a latest selected Agent or substitutes a newer generation/index.
     * @throws CancellationException if synchronous port delivery is cancelled.
     * @throws Exception if synchronous port delivery fails.
     */
    public fun checkOut(generation: Long, index: Long): Boolean
    public fun checkOut(generation: Long, index: Long, partIndex: Int): Boolean =
        display.value.window.entryAtOrNull(index, partIndex) != null && checkOut(generation, index)
    /** Retries the failed index scan or older-page load without tearing down live subscriptions. */
    public fun retry(): Unit {}
    /** Idempotently cancel child jobs only; never closes borrowed sources. */
    override fun close(): Unit
}
