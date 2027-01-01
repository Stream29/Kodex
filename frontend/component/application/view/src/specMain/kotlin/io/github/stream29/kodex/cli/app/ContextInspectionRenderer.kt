package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextItemKind
import io.github.stream29.kodex.agentstorage.contract.ContextMediaCategory
import io.github.stream29.kodex.agentstorage.contract.ContextRestrictedReason
import io.github.stream29.kodex.agentstorage.contract.ContextToolCallFormat

/** Shared host-independent timing, minimum popup geometry, and English copy constants. */
public object ContextInspectionUiSpec {
    /** Real pointer-motion settle delay before mounting hover and reading item body. */
    public const val HoverOpenDelayMillis: Long = 300L

    /** Bridge grace when leaving a mounted popup or crossing from side label across the color track. */
    public const val HoverBridgeGraceMillis: Long = 180L

    /** Quiet interval separating discrete Web scroll steps across block/item edges. */
    public const val WebScrollEdgeSilenceMillis: Long = 180L

    public const val WebPopupGapDp: Int = 4
    public const val WebPopupMinWidthDp: Int = 240
    public const val WebPopupMinHeightDp: Int = 120
    public const val WebSideLabelRowHeightDp: Double = 24.0

    public const val TuiPopupGapCols: Int = 1
    public const val TuiPopupMinWidthCols: Int = 24
    public const val TuiPopupMinHeightRows: Int = 4
    public const val TuiSideLabelRowHeightRows: Double = 1.0

    public const val PanelTitle: String = "Context Inspection"
    public const val MeterUnitLabel: String = "Estimated tokens"
    public const val RetryLabel: String = "Retry"
    public const val NoMeasuredTokensLabel: String = "No measured tokens"
    public const val TooManyItemsLabel: String = "Too many items to display the full window"
    public const val StructureOnlyNoticeLabel: String = "Hover unavailable"
    public const val InsufficientHoverSpaceLabel: String = "Expand window to inspect content"
    public const val PartialHistoryLabel: String = "Partial history"
    public const val CurrentWorkspaceLabel: String = "Current workspace"
    public const val AcpCandidateNoticeLabel: String = "ACP candidate only"

    /** Ordered TUI right-rail tab captions from widest to narrowest. */
    public val TuiRailTabLabels: List<String> = listOf("[Context]", "[Ctx]", "[I]", "I")
}

/**
 * Closed English status codes for the Context Inspection right-sidebar panel.
 * Renderers derive all English messages and retryability from these codes, never raw exceptions.
 */
public sealed interface ContextInspectionPanelStatus {
    public data object NoAgentSelected : ContextInspectionPanelStatus
    public data object Loading : ContextInspectionPanelStatus
    public data object NoCommittedHistory : ContextInspectionPanelStatus
    public data class TooManyItems(public val limit: Int) : ContextInspectionPanelStatus
    public data object TimedOut : ContextInspectionPanelStatus
    public data object AccessDenied : ContextInspectionPanelStatus
    public data object AuthenticationExpired : ContextInspectionPanelStatus
    public data object AgentUnavailable : ContextInspectionPanelStatus
    public data object ProtocolIncompatible : ContextInspectionPanelStatus
    public data object GenerationChanged : ContextInspectionPanelStatus
    public data object LoadFailed : ContextInspectionPanelStatus
}

/** Closed issue codes for A73 current workspace sources without leaking paths or environment IDs. */
public enum class ContextWorkspaceSourceIssueCode {
    WorkingDirectoryMissing,
    EnvironmentOffline,
    ScanTruncated,
    OptionalSourceFailed,
    MergeTailDropped,
    ProjectBudgetTruncated,
    SnapshotLimitReached,
}

/** Closed status codes for personal on-demand A73 current workspace source reads. */
public sealed interface ContextWorkspaceSourcesStatus {
    public data object NotLoaded : ContextWorkspaceSourcesStatus
    public data object Loading : ContextWorkspaceSourcesStatus
    public data class CompleteEmpty(public val readAtLabel: String?) : ContextWorkspaceSourcesStatus
    public data class Complete(public val itemCount: Int, public val readAtLabel: String?) : ContextWorkspaceSourcesStatus
    public data class Partial(
        public val itemCount: Int,
        public val issues: List<ContextWorkspaceSourceIssueCode>,
        public val readAtLabel: String?,
    ) : ContextWorkspaceSourcesStatus
    public data class Unavailable(
        public val issues: List<ContextWorkspaceSourceIssueCode>,
    ) : ContextWorkspaceSourcesStatus
    public data object SnapshotExpired : ContextWorkspaceSourcesStatus
    public data object AccessDenied : ContextWorkspaceSourcesStatus
    public data object Busy : ContextWorkspaceSourcesStatus
    public data class Failed(public val retryable: Boolean) : ContextWorkspaceSourcesStatus
}

/** Resolved English copy and action eligibility for [ContextInspectionPanelStatus]. */
public data class ContextInspectionStatusPresentation(
    public val message: String,
    public val isError: Boolean,
    public val canRetry: Boolean,
    public val clearsAxisState: Boolean,
)

/**
 * Quiet local status notice for A73 workspace sources (never exposes manual Read/Refresh buttons; §3, §4).
 */
public data class ContextWorkspaceSourcesNotice(
    public val label: String,
    public val detailMessages: List<String> = emptyList(),
    public val isLoading: Boolean = false,
    public val isError: Boolean = false,
    public val canRetry: Boolean = false,
)

/**
 * Compact axis legend shown once above the proportional track (replaces the old multi-row header,
 * zoom buttons, zoom multiplier, total token count, `Built-in runner`, and default copy; §4, §6).
 */
public data class ContextInspectionLegendState(
    /** Single-occurrence meter unit label (`"Estimated tokens"`). */
    public val meterUnitLabel: String = ContextInspectionUiSpec.MeterUnitLabel,
    /** Compact notice folded into the legend when hover is unavailable on this host (§4). */
    public val structureOnlyLabel: String? = null,
    /** Local label shown only when the active compaction cut is ambiguous (`"Partial history"`, §6). */
    public val partialHistoryLabel: String? = null,
    /** Shown only for ACP runners (`"ACP candidate only"`); always `null` for built-in runners (§4, §6). */
    public val runnerNoticeLabel: String? = null,
    /** Quiet workspace-sources status/warning/error notice when actionable or notable (§3). */
    public val sourcesNotice: ContextWorkspaceSourcesNotice? = null,
    /** True while overview follow is paused during detail reading (§2). */
    public val isReadingPaused: Boolean = false,
    /** True when a newer update is pending behind reading pause or a retained-graph failure (§2). */
    public val hasPendingUpdate: Boolean = false,
)

/** Origin surface of a hover candidate (used for 180ms cross-axis protection from side labels). */
public enum class ContextAxisHoverSurface {
    ColorTrack,
    SideLabel,
    Popup,
}

/**
 * Preserves the exact hit row type and full-group summary when hovering a side label or
 * aggregated track region so the first item never replaces a group summary (§6).
 */
public sealed interface ContextAxisHoverHitContext {
    public data class ParentGroup(
        public val summary: ContextAxisParentGroupView,
    ) : ContextAxisHoverHitContext

    public data class Subclass(
        public val summary: ContextAxisSubclassView,
        public val parentShortLabel: String,
    ) : ContextAxisHoverHitContext

    public data class SingleItem(
        public val entryIndex: Int,
    ) : ContextAxisHoverHitContext

    public data class DenseCluster(
        public val range: ContextAxisEntryRange,
        public val measuredTokens: Long,
        public val shareOfAxis: Double?,
        public val itemCount: Int,
        public val unmeasuredCount: Int,
    ) : ContextAxisHoverHitContext

    public data class EdgeNotch(
        public val range: ContextAxisEntryRange,
        public val itemCount: Int,
        public val unmeasuredCount: Int,
    ) : ContextAxisHoverHitContext
}

/** Active or pending hover target bound strictly to a closed entry range, active index, and hit context. */
public data class ContextAxisHoverTargetState(
    public val range: ContextAxisEntryRange,
    public val currentEntryIndex: Int,
    public val anchorY: Double,
    public val originSurface: ContextAxisHoverSurface,
    public val targetKey: ContextAxisTargetKey,
    public val title: String,
    public val provenanceLabel: String,
    public val hitContext: ContextAxisHoverHitContext = ContextAxisHoverHitContext.SingleItem(currentEntryIndex),
) {
    init {
        require(currentEntryIndex in range) {
            "currentEntryIndex=$currentEntryIndex must lie within $range."
        }
    }

    /** 1-based ordinal inside [range] (e.g. `1` in `1 / 8`). */
    public val ordinalInRange: Int
        get() = currentEntryIndex - range.startInclusive + 1

    public val rangeCount: Int
        get() = range.count
}

/**
 * Pure cross-axis hover bridge state shared by Web and TUI.
 *
 * When the pointer leaves a side label moving left across the color track toward the left-anchored
 * popup, [active] stays mounted for 180ms while [deferredCandidate] records only the most recent
 * traversed real target without issuing any remote body read.
 */
public data class ContextAxisHoverBridgeState(
    public val active: ContextAxisHoverTargetState? = null,
    public val isMounted: Boolean = false,
    public val isBridgingAcrossAxis: Boolean = false,
    public val deferredCandidate: ContextAxisHoverTargetState? = null,
) {
    public companion object {
        public val Empty: ContextAxisHoverBridgeState = ContextAxisHoverBridgeState()
    }
}

/**
 * Structured monospace rendering style derived strictly from A68 `toolCallFormat` and `ToolResult`
 * (never guessed from body text; §5, §6).
 */
public enum class ContextInspectionHoverBodyStyle {
    /** Conventional soft-wrapped body without a specialized section header. */
    Plain,
    /** Accented monospace body titled `"Script"` (`ContextToolCallFormat.Script`). */
    Script,
    /** Accented monospace body titled `"Patch"` (`ContextToolCallFormat.Patch`). */
    Patch,
    /** Accented monospace body titled `"Tool output"` (`ContextItemKind.ToolResult`). */
    ToolOutput,
}

/** Closed hover popup body states; original user/file text is never translated. */
public sealed interface ContextInspectionHoverBodyState {
    public data object Loading : ContextInspectionHoverBodyState

    public data class TextBlock(
        public val block: Int,
        public val lastBlock: Int,
        public val startUtf16: Int,
        public val totalUtf16: Int,
        public val text: String,
    ) : ContextInspectionHoverBodyState {
        public val hasPreviousBlock: Boolean
            get() = block > 0

        public val hasNextBlock: Boolean
            get() = block < lastBlock
    }

    public data class LocalTemplate(
        public val template: ContextAxisTemplateKind,
        public val clientVersion: String?,
        public val text: String,
        public val block: Int = 0,
        public val lastBlock: Int = 0,
        public val startUtf16: Int = 0,
        public val totalUtf16: Int = text.length,
        public val disclosureNote: String? = null,
    ) : ContextInspectionHoverBodyState {
        public val hasPreviousBlock: Boolean
            get() = block > 0

        public val hasNextBlock: Boolean
            get() = block < lastBlock
    }

    public data object IdentityMarker : ContextInspectionHoverBodyState

    public data class Restricted(
        public val reason: ContextRestrictedReason,
        public val explanation: String,
    ) : ContextInspectionHoverBodyState

    public data class Media(
        public val category: ContextMediaCategory,
        public val safeDetail: String?,
        public val explanation: String,
    ) : ContextInspectionHoverBodyState

    public data object Unknown : ContextInspectionHoverBodyState

    public data object InsufficientSpace : ContextInspectionHoverBodyState
    public data object SnapshotUnavailable : ContextInspectionHoverBodyState
    public data object SourceUnavailable : ContextInspectionHoverBodyState
    public data object LoadFailed : ContextInspectionHoverBodyState
}

/**
 * Complete read-only state for the left-anchored non-focusing hover popup (§6, §6.1).
 *
 * Uses zero middle-dot separators, keeps [title] fixed to the item's concise label + `#N` ordinal
 * regardless of [bodyStyle], preserves full group summary via [groupSummaryLabel], and provides
 * single-pass UTF-16 logical line boundaries ([lineIndex]) bound to [blockIdentity].
 */
public data class ContextInspectionHoverPopupState(
    public val target: ContextAxisHoverTargetState,
    /** Fixed first line showing current item name and `#N` ordinal (never renamed by `toolCallFormat`). */
    public val title: String,
    /** Optional path hierarchy (e.g. `"Compacted context / Retained"`, `"Instructions & sources / Skills"`). */
    public val hierarchyPath: String?,
    /** Full group/subgroup/cluster summary when hovering a multi-item group or cluster (§6). */
    public val groupSummaryLabel: String?,
    /** Concise provenance (e.g. `"Current workspace"`, `"Stored history #42:0"`, `"Local template v0.24.0"`). */
    public val provenanceLabel: String,
    /** Checkpoint metadata shown only inside compaction-section item details (§6). */
    public val checkpointLabel: String?,
    /** Optional read timestamp for live workspace sources (§6). */
    public val readAtLabel: String?,
    /** Exact quantity and full-axis share without middle dots (distinguishes zero, marker, and unmeasured). */
    public val metricLabel: String,
    /** Group ordinal (e.g. `"1 / 8"`) when `target.rangeCount > 1`, `null` for single items. */
    public val ordinalLabel: String?,
    /** Current block position (e.g. `"Block 1/2"`) when a multi-block text payload is loaded, else `null`. */
    public val blockPositionLabel: String?,
    /** Structured body style (`Plain`, `Script`, `Patch`, `ToolOutput`) derived from A68 metadata. */
    public val bodyStyle: ContextInspectionHoverBodyStyle,
    /** English section header (`"Script"`, `"Patch"`, `"Tool output"`) for accented monospace bodies, else `null`. */
    public val bodySectionHeader: String?,
    public val body: ContextInspectionHoverBodyState,
    /** Stable block identity excluding axis `entryIndex` for layout/selection retention across prefix shifts (§6.1). */
    public val blockIdentity: ContextBlockContentIdentity?,
    /** Single-pass UTF-16 logical line boundary index for arrived `TextBlock`/`LocalTemplate`, else `null` (§6.1). */
    public val lineIndex: ContextBlockLineIndex?,
    /** True iff a local `Retry` action is valid for the current body error (`SourceUnavailable` or retryable failure). */
    public val canRetryBody: Boolean,
    public val footerHintLabel: String?,
    public val alignToBottomOnOpen: Boolean = false,
    public val disclosureNote: String? = null,
)

/**
 * Renderer-owned opaque placement for the Context Inspection axis container and its left-of-axis
 * popup space. Updated by [ContextInspectionRenderer.Panel] when placed, resized, or disposed.
 */
public interface ContextInspectionAxisPlacement {
    public val isPlaced: Boolean
    public val hasSufficientHoverSpace: Boolean
    public val layoutToken: Any
        get() = this
}

/** Renderer-owned opaque placement for an active Context Inspection hover popup. */
public interface ContextInspectionHoverInteraction {
    public val side: SessionSidebarSide
    public val target: ContextAxisHoverTargetState
    public val isPlaced: Boolean
    public val hasSufficientSpace: Boolean
        get() = true
    public val placement: ContextInspectionAxisPlacement?
        get() = null
}

/** Complete read-only panel view state consumed identically by Web and TUI renderers (§4, §6). */
public data class ContextInspectionPanelViewState(
    public val legend: ContextInspectionLegendState,
    public val status: ContextInspectionStatusPresentation?,
    public val snapshot: ContextAxisViewSnapshot?,
    public val viewport: ContextAxisViewportState,
    public val activeHoveredEntryIndex: Int?,
    public val supportsHover: Boolean,
    /** True while an application popup/menu occludes the panel (keeps panel mounted, disables interaction; §1). */
    public val isInteractionBlocked: Boolean = false,
)

/**
 * Pure UI callbacks exposed to Web and TUI panel renderers (§2, §3, §4).
 *
 * Removes obsolete manual buttons (`Inspect latest`, `Read/Refresh current sources`, toolbar zoom/Fit)
 * while preserving focused-axis keyboard zoom/Fit, drag/pinch pause reporting, and local retries.
 */
public class ContextInspectionPanelActions(
    public val onViewportChanged: (ContextAxisViewportState) -> Unit,
    public val onResetFit: () -> Unit,
    public val onZoomStep: (zoomIn: Boolean) -> Unit,
    /** Reports start/end/cancel/blur/occlusion/unmount of drag or pinch gestures into reading-pause state (§2, §4). */
    public val onGestureActiveChanged: (active: Boolean, userInitiated: Boolean) -> Unit,
    /** Non-null only when the A68 axis lane is in a locally retryable failure state (§3). */
    public val onRetryAxis: (() -> Unit)?,
    /** Non-null only when the A73 workspace-sources lane is in a locally retryable failure/unavailable state (§3). */
    public val onRetryCurrentSources: (() -> Unit)?,
    public val onTrackHoverChanged: (ContextAxisTrackHit?, Boolean) -> Unit,
    public val onSideLabelHoverChanged: (ContextAxisSideLabelView?, Boolean) -> Unit,
    public val onDismissHover: () -> Unit,
    public val onAxisPlacementChanged: (ContextInspectionAxisPlacement?) -> Unit = {},
)

/** Callbacks for the non-focusing left-anchored hover popup. */
public class ContextInspectionHoverPopupActions(
    public val onPopupHoverChanged: (Boolean) -> Unit,
    public val onPopupMountChanged: (Boolean) -> Unit,
    public val onStepBlock: (forward: Boolean) -> Unit,
    public val onStepItemInRange: (forward: Boolean) -> Unit,
    public val onRetryBody: (() -> Unit)?,
)

/**
 * Shared renderer interface implemented separately by `app/web/renderer` and `app/tui/renderer`
 * against the exact same [ContextInspectionPanelViewState] and [ContextInspectionHoverPopupState].
 */
public interface ContextInspectionRenderer {
    public val supportsHover: Boolean

    /**
     * Checks whether the renderer currently has sufficient left-of-axis space for [interaction]
     * (`240dp x 120dp` with `4dp` gap on Web, `24 cols x 4 rows` with `1 col` gap on TUI).
     * Shared hover orchestration skips body reads whenever this returns `false`.
     */
    public fun hasSufficientHoverSpace(interaction: ContextInspectionHoverInteraction): Boolean =
        interaction.hasSufficientSpace

    @Composable
    public fun Panel(
        state: ContextInspectionPanelViewState,
        actions: ContextInspectionPanelActions,
    )

    @Composable
    public fun HoverPopup(
        interaction: ContextInspectionHoverInteraction,
        state: ContextInspectionHoverPopupState,
        actions: ContextInspectionHoverPopupActions,
    )
}

/** Closed English label for a parent group (`"Instructions & sources"` / `"Compacted context"`, §6). */
public expect fun contextAxisParentGroupLabel(kind: ContextAxisParentGroupKind): String

/** Short parent prefix label for indented subgroups (`"Input"` / `"Compacted"`, §6). */
public expect fun contextAxisParentGroupShortLabel(kind: ContextAxisParentGroupKind): String

/** Closed English label for a semantic subclass (`"Saved instructions"`, `"Skills"`, `"Retained"`, etc., §6). */
public expect fun contextAxisSubclassLabel(kind: ContextAxisSubclassKind): String

/** Closed English label for a history item kind (`"Tool call"`, `"Tool output"`, `"Assistant"`, etc., §6). */
public expect fun contextAxisHistoryKindLabel(kind: ContextItemKind): String

/** Closed English provenance label for a target key (zero middle dots; prefixes live sources as `"Current workspace"`, §6). */
public expect fun contextAxisProvenanceLabel(
    key: ContextAxisTargetKey,
    clientVersion: String? = null,
): String

/** Closed English explanation for a restricted item/field reason (no raw diagnostics). */
public expect fun contextRestrictedReasonLabel(reason: ContextRestrictedReason): String

/** Closed English explanation for a media placeholder (category + optional safe detail). */
public expect fun contextMediaPlaceholderLabel(
    category: ContextMediaCategory,
    safeDetail: String?,
): String

/** Closed English label for a current-workspace source issue code. */
public expect fun contextWorkspaceSourceIssueLabel(issue: ContextWorkspaceSourceIssueCode): String

/** Closed English checkpoint detail label for compaction-section details (zero middle dots, §6). */
public expect fun contextAxisCheckpointLabel(cut: ContextCompactionCut?): String?

/** Formats an English panel status presentation from closed [status] codes, respecting [retryableOverride]. */
public expect fun contextInspectionStatusPresentation(
    status: ContextInspectionPanelStatus,
    retryableOverride: Boolean? = null,
): ContextInspectionStatusPresentation

/** Formats a quiet workspace-sources notice for notable/warning/failure states, or `null` when idle/complete without issues. */
public expect fun contextWorkspaceSourcesNoticeOrNull(
    status: ContextWorkspaceSourcesStatus,
): ContextWorkspaceSourcesNotice?

/** Builds the single-line quiet axis legend state (§4, §6). */
public expect fun buildContextInspectionLegendState(
    snapshot: ContextAxisViewSnapshot?,
    supportsHover: Boolean,
    currentSourcesStatus: ContextWorkspaceSourcesStatus,
    isReadingPaused: Boolean = false,
    hasPendingUpdate: Boolean = false,
): ContextInspectionLegendState

/** Formats a grouped integer count (e.g. `"127,745"`). */
public expect fun formatContextInteger(value: Long): String

/** Formats a compact narrow-column integer (e.g. `"12.8k"`, `"1.2M"`, `"840"`). */
public expect fun formatContextCompactInteger(value: Long): String

/** Formats an English singular/plural item count (e.g. `"1 item"`, `"537 items"`). */
public expect fun formatContextItemCount(count: Int): String

/** Formats an English full-axis share percentage (e.g. `"16%"`, `"1.6%"`, `"0.04%"`, `"<0.01%"`). */
public expect fun formatContextSharePercent(share: Double?): String?

/** Derives structured body style strictly from A68 [toolCallFormat] and [itemKind] (never text heuristics; §5, §6). */
public expect fun resolveContextHoverBodyStyle(
    itemKind: ContextItemKind?,
    toolCallFormat: ContextToolCallFormat?,
    body: ContextInspectionHoverBodyState,
): ContextInspectionHoverBodyStyle

/** Returns the English section header (`"Script"`, `"Patch"`, `"Tool output"`) for [style], or `null` for `Plain`. */
public expect fun contextHoverBodySectionHeaderOrNull(
    style: ContextInspectionHoverBodyStyle,
): String?

/** Builds an immediate safe placeholder hover body for known restricted/media/unknown/identity entries, or `null` if a body read is needed. */
public expect fun immediateContextHoverBodyOrNull(
    entry: ContextAxisEntryView,
): ContextInspectionHoverBodyState?

/** Builds a [ContextInspectionHoverPopupState] with hierarchical path, preserved group summary, body style, and line index (§6, §6.1). */
public expect fun buildContextInspectionHoverPopupState(
    target: ContextAxisHoverTargetState,
    entry: ContextAxisEntryView,
    body: ContextInspectionHoverBodyState,
    cut: ContextCompactionCut? = null,
    toolCallFormat: ContextToolCallFormat? = null,
    readAtLabel: String? = null,
    blockIdentity: ContextBlockContentIdentity? = null,
    lineIndex: ContextBlockLineIndex? = null,
    canRetryBody: Boolean = false,
    alignToBottomOnOpen: Boolean = false,
    disclosureNote: String? = null,
): ContextInspectionHoverPopupState

/** Pure state transition when leaving a mounted side-label hover across the color track toward the left popup. */
public expect fun beginContextHoverCrossAxisBridge(
    state: ContextAxisHoverBridgeState,
): ContextAxisHoverBridgeState

/** Records the latest real hovered track candidate during an active cross-axis bridge without replacing [ContextAxisHoverBridgeState.active]. */
public expect fun recordContextHoverCrossAxisCandidate(
    state: ContextAxisHoverBridgeState,
    candidate: ContextAxisHoverTargetState?,
): ContextAxisHoverBridgeState

/** Cancels cross-axis bridging (for example when pointer enters the mounted popup or returns to the original side label). */
public expect fun cancelContextHoverCrossAxisBridge(
    state: ContextAxisHoverBridgeState,
): ContextAxisHoverBridgeState

/** Commits any deferred candidate after bridge grace expires (caller then starts a fresh 300ms real-move delay). */
public expect fun settleContextHoverCrossAxisBridge(
    state: ContextAxisHoverBridgeState,
): ContextAxisHoverTargetState?
