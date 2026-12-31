package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextItemKind
import io.github.stream29.kodex.agentstorage.contract.ContextMediaCategory
import io.github.stream29.kodex.agentstorage.contract.ContextRestrictedReason
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind

/** Shared host-independent timing, minimum popup geometry, and English copy constants. */
public object ContextInspectionUiSpec {
    /** Real pointer-motion settle delay before mounting hover and reading item body (`pre-A.md` L143). */
    public const val HoverOpenDelayMillis: Long = 300L

    /** Bridge grace when leaving a mounted popup or crossing from side label across the color track (`pre-cost.md` L95). */
    public const val HoverBridgeGraceMillis: Long = 180L

    /** Quiet interval separating discrete Web scroll steps across block/item edges (`R10c` L54). */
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
    public const val FitButtonLabel: String = "Fit"
    public const val ZoomInLabel: String = "+"
    public const val ZoomOutLabel: String = "-"
    public const val ZoomInAriaLabel: String = "Zoom in context axis"
    public const val ZoomOutAriaLabel: String = "Zoom out context axis"
    public const val FitAriaLabel: String = "Reset context axis zoom to fit full window"
    public const val InspectLatestLabel: String = "Inspect latest"
    public const val ReadCurrentSourcesLabel: String = "Read current sources"
    public const val RefreshCurrentSourcesLabel: String = "Refresh current sources"
    public const val RetryLabel: String = "Retry"
    public const val NoMeasuredTokensLabel: String = "No measured tokens"
    public const val TooManyItemsLabel: String = "Too many items to display the full window"
    public const val StructureOnlyNoticeLabel: String = "Structure view only (hover unavailable on this device)"
    public const val InsufficientHoverSpaceLabel: String = "Expand window to inspect content"
    public const val DynamicSourcesNotArchivedLabel: String = "Workspace sources are not archived with history"

    /** Ordered TUI right-rail tab captions from widest to narrowest (`pre-A.md` L136). */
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
    public data object Failed : ContextWorkspaceSourcesStatus
}

/** Resolved English copy and action eligibility for [ContextInspectionPanelStatus]. */
public data class ContextInspectionStatusPresentation(
    public val message: String,
    public val isError: Boolean,
    public val canRetry: Boolean,
    public val clearsAxisState: Boolean,
)

/** Resolved English copy for [ContextWorkspaceSourcesStatus]. */
public data class ContextWorkspaceSourcesPresentation(
    public val actionLabel: String,
    public val badgeLabel: String?,
    public val detailMessages: List<String>,
    public val isLoading: Boolean,
    public val isError: Boolean,
    public val canTriggerRead: Boolean,
)

/**
 * Top bar state for Web and TUI Context Inspection panels.
 *
 * Intentionally excludes `Through #<index>` and manual commit-number jump inputs (`#11331:3218`).
 */
public data class ContextInspectionHeaderState(
    public val title: String,
    public val meterLabel: String,
    public val totalSummaryLabel: String,
    public val checkpointLabel: String?,
    public val runnerBadgeLabel: String?,
    public val zoomLabel: String,
    public val canZoomIn: Boolean,
    public val canZoomOut: Boolean,
    public val canResetFit: Boolean,
    public val hasNewerHead: Boolean,
    public val currentSources: ContextWorkspaceSourcesPresentation,
)

/** Origin surface of a hover candidate (used for 180ms cross-axis protection from side labels). */
public enum class ContextAxisHoverSurface {
    ColorTrack,
    SideLabel,
    Popup,
}

/** Active or pending hover target bound strictly to a closed entry range and one active index. */
public data class ContextAxisHoverTargetState(
    public val range: ContextAxisEntryRange,
    public val currentEntryIndex: Int,
    public val anchorY: Double,
    public val originSurface: ContextAxisHoverSurface,
    public val targetKey: ContextAxisTargetKey,
    public val title: String,
    public val provenanceLabel: String,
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
 * Pure cross-axis hover bridge state shared by Web and TUI (`pre-cost.md` L95).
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

/** Complete read-only state for the left-anchored non-focusing hover popup. */
public data class ContextInspectionHoverPopupState(
    public val target: ContextAxisHoverTargetState,
    public val ordinalLabel: String,
    public val metricLabel: String,
    public val provenanceLabel: String,
    public val body: ContextInspectionHoverBodyState,
    public val footerHintLabel: String?,
    public val alignToBottomOnOpen: Boolean = false,
    public val subtitle: String? = null,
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

/** Complete read-only panel view state consumed identically by Web and TUI renderers. */
public data class ContextInspectionPanelViewState(
    public val header: ContextInspectionHeaderState,
    public val status: ContextInspectionStatusPresentation?,
    public val snapshot: ContextAxisViewSnapshot?,
    public val viewport: ContextAxisViewportState,
    public val activeHoveredEntryIndex: Int?,
    public val supportsHover: Boolean,
    public val structureOnlyNotice: String?,
)

/** Pure UI callbacks exposed to Web and TUI panel renderers (no `Through` jump callbacks). */
public class ContextInspectionPanelActions(
    public val onZoomIn: () -> Unit,
    public val onZoomOut: () -> Unit,
    public val onResetFit: () -> Unit,
    public val onViewportChanged: (ContextAxisViewportState) -> Unit,
    public val onInspectLatest: (() -> Unit)?,
    public val onReadCurrentSources: (() -> Unit)?,
    public val onRetry: (() -> Unit)?,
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

/** Closed English label for a parent group (`Context Injection Prefix` / `Compaction Prefix`). */
public expect fun contextAxisParentGroupLabel(kind: ContextAxisParentGroupKind): String

/** Closed English label for a semantic subclass (`Saved Instructions`, `Handoff`, etc.). */
public expect fun contextAxisSubclassLabel(kind: ContextAxisSubclassKind): String

/** Closed English label for a history item kind (never leaks message text or tool names). */
public expect fun contextAxisHistoryKindLabel(kind: ContextItemKind): String

/** Closed English provenance label for a target key (distinguishes saved, local template, current source, history). */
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

/** Closed English checkpoint badge (`Checkpoint #1914:0` or `Partial history · Checkpoint #1914:0`, never `Through`). */
public expect fun contextAxisCheckpointLabel(cut: ContextCompactionCut?): String?

/** Closed English runner badge (`Built-in` or `ACP · candidate append only`). */
public expect fun contextAxisRunnerBadgeLabel(runner: ContextRunnerKind): String

/** Formats an English panel status presentation from closed [status] codes. */
public expect fun contextInspectionStatusPresentation(
    status: ContextInspectionPanelStatus,
): ContextInspectionStatusPresentation

/** Formats an English current-sources presentation from closed [status] codes. */
public expect fun contextWorkspaceSourcesPresentation(
    status: ContextWorkspaceSourcesStatus,
): ContextWorkspaceSourcesPresentation

/** Formats a grouped integer count (e.g. `"127,745"`). */
public expect fun formatContextInteger(value: Long): String

/** Formats an English singular/plural item count (e.g. `"1 item"`, `"537 items"`). */
public expect fun formatContextItemCount(count: Int): String

/** Formats an English full-axis share percentage (e.g. `"18.5%"`, `"0.04%"`, `"<0.01%"`). */
public expect fun formatContextSharePercent(share: Double?): String?

/** Formats a compact English zoom caption (e.g. `"1x"`, `"2x"`, `"12.5x"`). */
public expect fun formatContextZoomLabel(zoom: Double): String

/** Formats the header state for a panel snapshot + viewport + current-sources status (zero `Through` fields). */
public expect fun buildContextInspectionHeaderState(
    snapshot: ContextAxisViewSnapshot?,
    viewport: ContextAxisViewportState,
    hasNewerHead: Boolean,
    currentSourcesStatus: ContextWorkspaceSourcesStatus,
): ContextInspectionHeaderState

/** Builds an immediate safe placeholder hover body for known restricted/media/unknown/identity entries, or `null` if a body read is needed. */
public expect fun immediateContextHoverBodyOrNull(
    entry: ContextAxisEntryView,
): ContextInspectionHoverBodyState?

/** Builds a [ContextInspectionHoverPopupState] with consistent English ordinal, metric, provenance, and footer hints. */
public expect fun buildContextInspectionHoverPopupState(
    target: ContextAxisHoverTargetState,
    entry: ContextAxisEntryView,
    body: ContextInspectionHoverBodyState,
    alignToBottomOnOpen: Boolean = false,
    subtitle: String? = null,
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
