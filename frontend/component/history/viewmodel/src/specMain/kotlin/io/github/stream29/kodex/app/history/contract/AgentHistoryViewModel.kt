package io.github.stream29.kodex.app.history.contract

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.SubagentEventHistoryItemViewModel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** Default revert/fork capability flow used by callers and fakes that do not gate on runner kind. */
public expect fun defaultHistoryCanRevertAndForkState(): StateFlow<Boolean>

/** Structural kind of a projected history row key within a history generation. */
public enum class HistoryRowKind {
    Committed,
    SealedWorkGroup,
    OpenWorkGroup,
}

/** Stable projected-row identity within a history generation. */
public data class HistoryRowKey(
    public val commitIndex: Long,
    public val partIndex: Int,
    public val kind: HistoryRowKind = HistoryRowKind.Committed,
) {
    public companion object {
        public fun sealedWorkGroup(anchor: HistoryPosition): HistoryRowKey =
            HistoryRowKey(anchor.commitIndex, anchor.partIndex, HistoryRowKind.SealedWorkGroup)

        public fun openWorkGroup(sealedThrough: HistoryPosition?): HistoryRowKey =
            HistoryRowKey(
                sealedThrough?.commitIndex ?: 0L,
                sealedThrough?.partIndex ?: 0,
                HistoryRowKind.OpenWorkGroup,
            )
    }
}

/** Visible creation, completion, and direct ask rows authorize identity navigation; only creation and completion match a return-anchor [kind]. */
internal fun HistoryItemWindow.findSubagentRow(
    child: AgentId,
    rowKey: HistoryRowKey? = null,
    kind: ChildKind? = null,
): HistoryRowKey? {
    for (position in 0 until size) {
        val item = peek(position) as? SubagentEventHistoryItemViewModel ?: continue
        if (rowKey != null && item.rowKey != rowKey) continue
        if (item.event.childAgentId != child) continue
        val key = keyAt(position)
        if (key is HistoryRowKey && key != item.rowKey) continue
        val matched = when (item.event) {
            is IndexEvent.NoSteer.SubagentCreated -> kind == null || kind == ChildKind.Creation
            is StableSubagentCompletedEvent -> kind == null || kind == ChildKind.Completion
            is StableSubagentAskEvent -> kind == null
        }
        if (matched) return item.rowKey
    }
    return null
}

/** Ownership, visibility, and nesting depth of live tail rows (pending tools and leading streaming work/status) at the newest edge. */
public data class HistoryLiveTailState(
    /** Whether live tail rows owned by the open work group are visible (false when hidden by collapse). */
    public val visible: Boolean = true,
    /** Structural nesting depth for owned live tail rows (`0` unowned, `1` under open WorkGroup). */
    public val depth: Int = 0,
) {
    init {
        require(depth in 0..1) { "Live tail nesting depth must be in 0..1, was $depth." }
        require(visible || depth > 0) { "Only an owned live tail (depth > 0) can be hidden by collapse." }
    }

    public companion object {
        public val Unowned: HistoryLiveTailState = HistoryLiveTailState(visible = true, depth = 0)
    }
}

/**
 * One immutable newest-first snapshot of the materialized history-item window.
 *
 * The window is the only first-level collection exposed to the View. Item access submits an
 * asynchronous prefetch hint; it never performs storage IO in composition/measurement.
 * The implementation loads pages before reaching either edge and evicts only over-budget pages
 * outside the reported viewport and its two-sided prefetch region.
 * Old snapshots remain structurally readable after replacement, but their released children
 * cannot start new reads. Paging commands on an obsolete snapshot are ignored.
 */
public interface HistoryItemWindow {
    /** Destructive replacement generation for context-action validation. */
    public val generation: Long

    /** Number of visible rows in this window projection. */
    public val size: Int

    /** An adjacent older page may be requested. */
    public val hasOlder: Boolean

    /** Newer stored history is outside this bounded window, not necessarily in the viewport. */
    public val hasNewer: Boolean

    /**
     * Returns the exact materialized child without submitting a prefetch access hint.
     * @throws IndexOutOfBoundsException if [index] is outside this snapshot's visible rows.
     */
    public fun peek(index: Int): HistoryItemViewModel

    /** Use as the lazy row key; older renderers may still use [peek] for viewport identity. */
    public fun keyAt(index: Int): Any = peek(index)

    /**
     * Structural nesting depth (`0`, `1`, or `2`) of the visible row at [index].
     * Expanded work groups and progress notes expose their children as separate rows in this window.
     */
    public fun nestingDepthAt(index: Int): Int = 0

    /** Ownership, visibility, and nesting depth of live tail rows at this window's newest edge. */
    public val liveTailState: HistoryLiveTailState
        get() = HistoryLiveTailState.Unowned

    /**
     * Returns that same child and submits an access hint for two-sided prefetch.
     * Hints during a load are retained and rechecked against the new window; stale-window hints
     * are ignored. This index addresses the bounded window, not a storage timeline.
     * @throws IndexOutOfBoundsException if [index] is outside this snapshot's visible rows.
     */
    public operator fun get(index: Int): HistoryItemViewModel
}

/** Current structural loading state of the materialized history sequence. */
public sealed interface AgentHistoryLoadState {
    /** Render initial/replacement loading independently of pending and streaming content. */
    public data object Initializing : AgentHistoryLoadState

    /** Render rows and enable paging, including an empty-history marker. */
    public data object Ready : AgentHistoryLoadState

    /** Keep existing rows and render the older-edge loading marker. */
    public data object LoadingOlder : AgentHistoryLoadState

    /** Keep existing rows and render the newer-edge loading marker. */
    public data object LoadingNewer : AgentHistoryLoadState

    /**
     * Render a failure marker rather than treating unreadable history as empty.
     * @throws IllegalArgumentException if [message] is blank.
     */
    public data class Failed(
        public val message: String,
        public val cause: Throwable? = null,
    ) : AgentHistoryLoadState {
        init {
            require(message.isNotBlank()) { "A history failure message must not be blank." }
        }
    }
}

/** A local or remote History read failure, retaining the exception for diagnostics. */
public data class HistoryReadFailure(public val cause: Throwable) {
    public val message: String get() = buildString {
        val seen = mutableListOf<Throwable>()
        var next: Throwable? = cause
        while (next != null) {
            val current = next
            if (seen.any { it === current }) break
            val detail = current.message?.takeIf(String::isNotBlank) ?: current.toString()
            if (seen.none { it.message?.contains(detail) == true }) {
                if (isNotEmpty()) append("; caused by ")
                append(detail)
            }
            seen += current
            next = current.cause
        }
    }
}

/** Semantic kind of the currently streaming Responses output item. */
public enum class HistoryStreamingKind {
    Message,
    AgentMessage,
    Reasoning,
    ToolCall,
    Unknown,
}

/** At most one active high-frequency row rendered after pending tools. */
public sealed interface HistoryStreamingItem {
    /** Render the turn-started indicator, before the stored window. */
    public data object Started : HistoryStreamingItem

    /** Render this borrowed high-frequency stream in one transient row. */
    public data class Output(
        public val kind: HistoryStreamingKind,
        public val events: SharedFlow<AgentStreamEvent>,
        /** Typed v0.15 snapshots; [events] is used only by the legacy adapter. */
        public val typed: HistoryStreamingOutput? = null,
    ) : HistoryStreamingItem

    /** Render the transient compaction indicator. */
    public data object Compacting : HistoryStreamingItem
}

/**
 * Generation- and stream-scoped identity of one standalone transient work group projected from a live stream.
 *
 * [afterMessagePartIndex] is `null` for a leading work segment (standalone only when no committed open work group
 * exists), or the `partIndex` of the immediately preceding streaming `Message` part.
 */
public data class HistoryStreamingWorkGroupKey(
    public val generation: Long,
    public val streamIdentity: Any,
    public val afterMessagePartIndex: UInt?,
)

/** One ordered presentation segment projected from a live [HistoryStreamingItem] in ascending `partIndex` order. */
public sealed interface HistoryStreamingSegment {
    /** Leading status indicator (`Started` or `Compacting`). */
    public data class LeadingStatus(
        public val item: HistoryStreamingItem,
    ) : HistoryStreamingSegment {
        init {
            require(item is HistoryStreamingItem.Started || item is HistoryStreamingItem.Compacting) {
                "LeadingStatus segment requires Started or Compacting, was $item."
            }
        }
    }

    /**
     * Contiguous work parts (`Reasoning` / `ToolCall`), or empty for a legacy non-message stream.
     *
     * When [afterMessagePartIndex] is `null` and a committed open work group exists (`liveTailState.depth > 0`),
     * this segment continues that open group; otherwise it forms a standalone transient work group.
     */
    public data class Work(
        public val parts: List<HistoryStreamingPart>,
        public val afterMessagePartIndex: UInt?,
    ) : HistoryStreamingSegment {
        init {
            require(parts.all { it !is HistoryStreamingPart.Message }) {
                "Streaming work segment must not contain message parts."
            }
        }
    }

    /**
     * Top-level assistant message segment (`Commentary` or `FinalAnswer`), always rendered at depth 0.
     *
     * [part] is `null` only for legacy untyped message streams; [showHeading] is `true` iff the immediately
     * preceding part was not a `Message`.
     */
    public data class Message(
        public val part: HistoryStreamingPart.Message?,
        public val showHeading: Boolean,
    ) : HistoryStreamingSegment
}

/** Projects this live stream into ordered segments separating leading/post-message work from top-level messages. */
public expect fun HistoryStreamingItem.projectSegments(): List<HistoryStreamingSegment>

/** Whether this live stream starts with work or status that can attach to an existing committed open work group. */
public expect fun HistoryStreamingItem.hasLeadingOpenWork(): Boolean

/** Complete accumulated parts of one flow, in part-index order. */
public data class HistoryStreamingOutput(public val stream: TurnStream, public val parts: List<HistoryStreamingPart>)

/** Semantic kind derived from the last part in [parts], or [HistoryStreamingKind.Unknown] when empty. */
public expect val HistoryStreamingOutput.kind: HistoryStreamingKind

public sealed interface HistoryStreamingPart {
    public val partIndex: UInt

    public data class Reasoning(override val partIndex: UInt, public val text: String) : HistoryStreamingPart
    public data class Message(
        override val partIndex: UInt, public val phase: MessagePhase, public val text: String,
    ) : HistoryStreamingPart
    public data class ToolCall(
        override val partIndex: UInt,
        public val callId: String,
        public val toolName: String,
        public val args: String,
        public val pendingTool: Boolean = false,
    ) : HistoryStreamingPart
}

/** Committed and transient rows are replaced in the same renderer-facing publication. */
public data class HistoryPresentation(
    public val window: HistoryItemWindow,
    public val streaming: HistoryStreamingItem?,
    public val pendingTools: List<PendingRecord>? = null,
)

/** Portable destination; it carries no widget offset, transient-prefix count or storage resolver. */
public sealed interface HistoryScrollTarget {
    /** Scroll to the logical newest position, including pending/streaming content. */
    public data object Latest : HistoryScrollTarget

    /** Scroll to this exact top-level child in the materialized window. */
    public data class Item(public val item: HistoryItemViewModel) : HistoryScrollTarget
}

/**
 * One immutable navigation presentation published only after its destination has been loaded.
 *
 * Equality is instance identity: repeated requests for the same destination publish distinct
 * instances. The renderer executes against [generation] and the exact child (if any), then
 * acknowledges this instance. Consuming an instance due to target invalidation or user scroll
 * takeover does not indicate visible navigation success. Unmounting does not consume it.
 * Superseding navigation, generation invalidation of its generation, destination eviction and
 * owner close withdraw it. A delayed invalidation of an older generation cannot withdraw newer
 * navigation. No retry or journal is implied.
 */
public class HistoryScrollEffect(
    public val generation: Long,
    public val target: HistoryScrollTarget,
    private val isTargetCurrent: () -> Boolean = { true },
) {
    /** A cross-page anchor may expire after the effect was published but before it is rendered. */
    public fun isCurrent(): Boolean = isTargetCurrent()
}

/**
 * History data and interaction owner for one materialized Agent.
 *
 * Stable items, pending tools, and the streaming item are independent projections. The View only
 * renders their state and sends scroll/explicit expansion commands; it never reads storage.
 * This is Agent history across index/work/unstable timelines, not one timeline or one Session.
 *
 * Initial loading reads a bounded tail. Access hints load adjacent pages, not single structural
 * chunks. The implementation uses 32-item pages, a 48-item initial load, a 16-item two-sided
 * prefetch distance and a soft 128-item budget. All counts address top-level items.
 * Whole-page eviction happens only over budget, outside the viewport plus prefetch region;
 * unusually large viewports can temporarily exceed that budget. Expensive payloads belong to cached item ViewModels.
 * Work Groups own their exact newest-first children while expanded and release them on collapse.
 * Cache invalidation replaces the generation and releases obsolete children; late reads cannot
 * publish into the new generation. Structural failures publish [AgentHistoryLoadState.Failed];
 * cancellation is not converted into a successful or empty load.
 * With an authoritative revert clock, destructive replacement is reconciled before navigation
 * for that revert clock. Completion of the same external write only reconciles the actual latest
 * cursor, not its older captured end; completion from an obsolete revert clock cannot regress the
 * window. Without a revert clock, destructive external-write completion still invalidates the local
 * generation, including a same-cursor rewrite, and withdraws its previous children/effect.
 *
 * The owner calls [close] when this Agent binding is released. Unmounting or changing tabs must
 * not close it. The renderer owns scroll state and focus/viewport presentation, and context
 * menus capture the displayed generation plus storage index and validate [contains] before acting.
 */
public interface AgentHistoryViewModel : AutoCloseable {
    /** Live disclosure intent, scoped to one history generation. */
    public val pendingAcpExpansion: StateFlow<Set<String>>? get() = null
    public fun setPendingAcpExpanded(generation: Long, toolCallId: String, expanded: Boolean): Unit {}
    /** Generation- and stream-scoped manual collapse state for standalone transient streaming work groups. */
    public val collapsedStreamingWorkGroups: StateFlow<Set<HistoryStreamingWorkGroupKey>>? get() = null
    /** Updates manual collapse state for one standalone streaming work group while its generation and stream stay active. */
    public fun setStreamingWorkGroupCollapsed(key: HistoryStreamingWorkGroupKey, collapsed: Boolean): Unit {}
    /** Atomically published materialized history items. */
    public val historyItems: StateFlow<HistoryItemWindow>

    /** Structural loading/failure presentation; payload failures remain on their exact children. */
    public val loadState: StateFlow<AgentHistoryLoadState>

    /** Pending tools in storage order; renderer reverses them independently of stored rows. */
    public val pendingTools: StateFlow<List<PendingRecord>>

    /** Failure of the current pending-tool read; cleared by a successful read or generation change. */
    public val pendingToolsFailure: StateFlow<HistoryReadFailure?>? get() = null

    /** Transient newest row, or null when no streaming presentation is active. */
    public val streamingItem: StateFlow<HistoryStreamingItem?>

    /** Atomic committed/transient frame. Null for older renderer fixtures. */
    public val presentation: StateFlow<HistoryPresentation>? get() = null

    /** Elapsed duration of the currently active turn, rendered by the composer. */
    public val activeTurnDuration: StateFlow<Duration?>

    /** Whether this binding supports Revert / Edit / Fork, independent of current runtime availability. */
    public val canRevertAndFork: StateFlow<Boolean>
        get() = defaultHistoryCanRevertAndForkState()

    /**
     * Portable intent, initially true. Genuine scrolling away sets false; genuine return to
     * newest may set true only without newer stored history. Explicit Latest navigation restores
     * true; exact-index navigation uses whether its loaded destination is the newest stored row.
     * Renderer height changes maintain follow locally, without a VM command.
     */
    public val followsLatest: StateFlow<Boolean>

    /** Single pending navigation slot, retained until exact acknowledgment or withdrawal. */
    public val pendingScrollEffect: StateFlow<HistoryScrollEffect?>

    /**
     * Reports actual visible top-level children from the exact captured [window].
     * Work Group nested content reports its owning top-level group. The latest valid report
     * protects visible items and their two-sided prefetch region during opposite-edge eviction.
     * It also refreshes the access hint. Stale/released windows or
     * foreign children are ignored; no payload read is started. The list is copied on acceptance.
     * An empty valid report clears retention, including when the renderer unmounts.
     * This operation is harmless after close and does not throw.
     */
    public fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>)

    /**
     * Updates follow intent from renderer-classified genuine pointer/keyboard scrolling.
     * The renderer sends true only when genuinely at newest; true is also rejected while the
     * captured [window] has newer storage. Focus relocation and programmatic scrolling must not
     * call this operation. Stale/released windows and calls after close are ignored; no throws.
     */
    public fun setFollowsLatest(window: HistoryItemWindow, followsLatest: Boolean)

    /**
     * Consumes only the exact pending [effect] instance via CAS after renderer execution, target
     * invalidation, or user scroll takeover once dispatched. Clearing for invalidation or takeover
     * does not indicate visible navigation success. A late/duplicate ack cannot clear a newer
     * instance. Calls after withdrawal/close are harmless; no throws.
     */
    public fun acknowledgeScrollEffect(effect: HistoryScrollEffect)

    /** Validates a generation-scoped stable storage target; false after close; no throws. */
    public fun contains(generation: Long, storageIndex: Long): Boolean

    /** Validates a generation-scoped main-history subagent row (created, completed, or ask) for [childAgentId]. */
    public fun containsSubagent(generation: Long, rowKey: HistoryRowKey, childAgentId: AgentId): Boolean {
        val window = historyItems.value
        return window.generation == generation && window.findSubagentRow(childAgentId, rowKey) != null
    }

    /**
     * Reads the applied (succeeded) patches in the turn containing this materialized patch row,
     * oldest first. Failed patch attempts are excluded. This does not expand rows or read
     * workspace files. An open turn is bounded by the head observed at invocation.
     *
     * @return The turn start, head and successful patches, or `null` without a recorded history source.
     * @throws IllegalStateException if the captured row or history generation is no longer current
     * or the returned turn starts after [patchIndex].
     */
    public suspend fun readTurnPatches(generation: Long, patchIndex: Long): AgentHistoryResult.TurnPatches? = null

    /** Resolves an explicit media reference to one recorded commit, never to a device file. */
    public suspend fun readRecordedImage(generation: Long, commitIndex: Long, attachmentIndex: Int?): String? = null

    /**
     * Restores follow intent and loads the latest bounded window before publishing a Latest
     * effect. Requests coalesce to the newest pending navigation even while reads are blocked
     * and the bounded command buffer is full. Generation invalidation precedes navigation for
     * that new generation, preserving a request already made for it; old-generation commands
     * cannot revive withdrawn destinations. No-op after close; load failures
     * publish Failed, not an effect; cancellation of the owner stops loading. No synchronous throws.
     */
    public fun requestScrollToLatest()

    /**
     * Enqueues navigation to a committed index-timeline storage position, materializing the
     * needed bounded window when absent. This is a scroll command only, never revert/fork/write.
     * The renderer retains the stable row anchor when paging displaces the opposite edge.
     * Repeated targets are distinct intents; the newest accepted navigation supersedes older
     * pending/in-flight navigation, including under bounded-buffer pressure.
     * A missing target falls back to the latest window; unreadable targets publish Failed. No-op after close; no synchronous throws.
     */
    public fun requestScrollToStorageIndex(storageIndex: Long)

    /** Navigate to the exact partIndex within an index group. */
    public fun requestScrollToRow(key: HistoryRowKey): Unit = requestScrollToStorageIndex(key.commitIndex)

    /** Locate and materialize a child event in the same read. Static histories can search their visible rows. */
    public fun requestScrollToChild(childId: AgentId, event: ChildKind, generation: Long, isCurrent: () -> Boolean) {
        val window = historyItems.value
        if (window.generation != generation || !isCurrent()) return
        window.findSubagentRow(childId, kind = event)?.let(::requestScrollToRow)
    }

    /** Retries the latest failed structural load, paging step or navigation. */
    public fun retry(): Unit {}

    /**
     * Releases cached payloads and Work Group children, closes the command loop, and cancels the
     * dedicated History scope. Borrowed storage/Agent state remains open. No backend rollback or
     * retry is implied; stale reads cannot republish a replacement window.
     * Pending navigation and viewport retention are withdrawn. Repeated close is harmless.
     * This operation performs local cleanup only and does not throw.
     */
    override fun close()
}
