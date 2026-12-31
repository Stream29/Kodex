package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.ContextAxisItem
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextHistoryKey
import io.github.stream29.kodex.agentstorage.contract.ContextInspectionContract
import io.github.stream29.kodex.agentstorage.contract.ContextItemKind
import io.github.stream29.kodex.agentstorage.contract.ContextMediaCategory
import io.github.stream29.kodex.agentstorage.contract.ContextRestrictedReason
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextSavedPrefix
import io.github.stream29.kodex.agentstorage.contract.ContextSettingField

/** Approved local client-version fixed templates displayed on the prefix portion of the axis. */
public enum class ContextAxisTemplateKind {
    KodexCli,
    BuiltInRuntime,
    AcpRuntime,
}

/** Safe category for current workspace sources without coupling renderers to `:rpc-routes`. */
public enum class ContextAxisWorkspaceSourceKind {
    Skill,
    AgentsMd,
}

/**
 * Pre-measured local template weights supplied by shared state once `:agent-core-context-settings`
 * and client version generation are wired.
 */
public data class ContextAxisTemplateWeights(
    public val cliEstimatedTokens: Long,
    public val runtimeEstimatedTokens: Long,
    public val clientVersion: String? = null,
) {
    init {
        require(cliEstimatedTokens >= 0L) {
            "cliEstimatedTokens must be non-negative: $cliEstimatedTokens."
        }
        require(runtimeEstimatedTokens >= 0L) {
            "runtimeEstimatedTokens must be non-negative: $runtimeEstimatedTokens."
        }
        require(clientVersion == null || clientVersion.isNotBlank()) {
            "clientVersion must be null or non-blank."
        }
    }
}

/** Measurement status of one current workspace source entry. */
public sealed interface ContextAxisWorkspaceSourceMeasure {
    public data class Measured(public val estimatedTokens: Long) : ContextAxisWorkspaceSourceMeasure {
        init {
            require(estimatedTokens >= 0L) { "Estimated tokens must be non-negative: $estimatedTokens." }
        }
    }

    public data class Restricted(public val reason: ContextRestrictedReason) : ContextAxisWorkspaceSourceMeasure
}

/** One ordered current workspace source entry without paths, names, or bodies. */
public data class ContextAxisWorkspaceSourceItem(
    public val index: Int,
    public val kind: ContextAxisWorkspaceSourceKind,
    public val measure: ContextAxisWorkspaceSourceMeasure,
) {
    init {
        require(index >= 0) { "ContextAxisWorkspaceSourceItem.index must be non-negative: $index." }
    }
}

/**
 * Verified current workspace source directory whose Agent, revertClock, runner, settingsPosition,
 * meterId, and snapshot validity match the active history axis.
 */
public data class ContextAxisWorkspaceSources(
    public val settingsPosition: HistoryPosition,
    public val runner: ContextRunnerKind,
    public val meterId: String,
    public val items: List<ContextAxisWorkspaceSourceItem>,
)

/** Top-level semantic parent groups surfaced in Fit when present (`CI-R14c`). */
public enum class ContextAxisParentGroupKind {
    ContextInjectionPrefix,
    CompactionPrefix,
}

/** Fine-grained semantic subclasses revealed under zoom. */
public enum class ContextAxisSubclassKind(public val parentGroup: ContextAxisParentGroupKind) {
    SavedInstructions(ContextAxisParentGroupKind.ContextInjectionPrefix),
    KodexCli(ContextAxisParentGroupKind.ContextInjectionPrefix),
    Runtime(ContextAxisParentGroupKind.ContextInjectionPrefix),
    AgentIdentity(ContextAxisParentGroupKind.ContextInjectionPrefix),
    Skills(ContextAxisParentGroupKind.ContextInjectionPrefix),
    AgentsMd(ContextAxisParentGroupKind.ContextInjectionPrefix),
    WorkingDirectory(ContextAxisParentGroupKind.ContextInjectionPrefix),
    RetainedHistory(ContextAxisParentGroupKind.CompactionPrefix),
    Handoff(ContextAxisParentGroupKind.CompactionPrefix),
    Summary(ContextAxisParentGroupKind.CompactionPrefix),
    NativeArtifact(ContextAxisParentGroupKind.CompactionPrefix),
}

/** Renderer-safe visual palette key for single bands and dense cluster blending. */
public enum class ContextAxisPaletteKey {
    PrefixSaved,
    PrefixTemplate,
    PrefixIdentity,
    PrefixCurrentSource,
    InputEvent,
    Model,
    ToolCall,
    ToolResult,
    OtherTool,
    CheckpointArtifact,
}

/**
 * Domain-separated target key for every entry on the unified axis.
 * Keeps history keys, saved-setting keys, local templates, identity markers, and A73 source indices
 * strictly distinct so hover reads never mix domains.
 */
public sealed interface ContextAxisTargetKey {
    public data class SavedSetting(
        public val position: HistoryPosition,
        public val field: ContextSettingField,
    ) : ContextAxisTargetKey

    public data class LocalTemplate(
        public val template: ContextAxisTemplateKind,
    ) : ContextAxisTargetKey

    public data object AgentIdentity : ContextAxisTargetKey

    public data class CurrentSource(
        public val index: Int,
        public val kind: ContextAxisWorkspaceSourceKind,
    ) : ContextAxisTargetKey

    public data class HistoryItem(
        public val key: ContextHistoryKey,
        public val kind: ContextItemKind,
    ) : ContextAxisTargetKey
}

/**
 * Weight classification distinguishing positive measured tokens, genuine zero measured text
 * (`Measured(0L)`), explicit zero-area identity marker (`ZeroMarker`), and unmeasured placeholders
 * (`Restricted`, `Media`, `Unknown`).
 */
public sealed interface ContextAxisWeightView {
    public val mass: Long
    public val isMeasured: Boolean
    public val isUnmeasured: Boolean

    public data class Measured(public val estimatedTokens: Long) : ContextAxisWeightView {
        init {
            require(estimatedTokens >= 0L) { "Measured tokens must be non-negative: $estimatedTokens." }
        }

        override val mass: Long get() = estimatedTokens
        override val isMeasured: Boolean get() = true
        override val isUnmeasured: Boolean get() = false
    }

    public data object ZeroMarker : ContextAxisWeightView {
        override val mass: Long get() = 0L
        override val isMeasured: Boolean get() = false
        override val isUnmeasured: Boolean get() = false
    }

    public data class Restricted(public val reason: ContextRestrictedReason) : ContextAxisWeightView {
        override val mass: Long get() = 0L
        override val isMeasured: Boolean get() = false
        override val isUnmeasured: Boolean get() = true
    }

    public data class Media(public val category: ContextMediaCategory) : ContextAxisWeightView {
        override val mass: Long get() = 0L
        override val isMeasured: Boolean get() = false
        override val isUnmeasured: Boolean get() = true
    }

    public data object Unknown : ContextAxisWeightView {
        override val mass: Long get() = 0L
        override val isMeasured: Boolean get() = false
        override val isUnmeasured: Boolean get() = true
    }
}

/** Half-open contiguous entry index range `[startInclusive, endExclusive)` bounding hover scrolling. */
public data class ContextAxisEntryRange(
    public val startInclusive: Int,
    public val endExclusive: Int,
) {
    init {
        require(startInclusive >= 0 && startInclusive < endExclusive) {
            "Invalid ContextAxisEntryRange: [$startInclusive, $endExclusive)."
        }
    }

    public val count: Int
        get() = endExclusive - startInclusive

    public operator fun contains(entryIndex: Int): Boolean =
        entryIndex in startInclusive until endExclusive

    public fun clamp(entryIndex: Int): Int =
        entryIndex.coerceIn(startInclusive, endExclusive - 1)
}

/** Renderer-safe description of one entry on the unified axis. Never carries raw text or paths. */
public data class ContextAxisEntryView(
    public val index: Int,
    public val key: ContextAxisTargetKey,
    public val parentGroup: ContextAxisParentGroupKind?,
    public val subclass: ContextAxisSubclassKind?,
    public val paletteKey: ContextAxisPaletteKey,
    public val weight: ContextAxisWeightView,
    public val massStart: Long,
    public val massEnd: Long,
    public val shareOfAxis: Double?,
    public val displayLabel: String,
    public val provenanceLabel: String,
) {
    public val isPrefix: Boolean
        get() = parentGroup == ContextAxisParentGroupKind.ContextInjectionPrefix

    public val isZeroArea: Boolean
        get() = massEnd == massStart

    /** True iff hover can render a safe local explanation immediately without a remote body fetch. */
    public val hasImmediatePlaceholder: Boolean
        get() = key is ContextAxisTargetKey.AgentIdentity ||
            weight is ContextAxisWeightView.Restricted ||
            weight is ContextAxisWeightView.Media ||
            weight is ContextAxisWeightView.Unknown
}

/** Full-group summary derived from the complete ordered axis (never recomputed from zoomed ranges). */
public data class ContextAxisParentGroupView(
    public val kind: ContextAxisParentGroupKind,
    public val label: String,
    public val range: ContextAxisEntryRange,
    public val massStart: Long,
    public val massEnd: Long,
    public val measuredTokens: Long,
    public val itemCount: Int,
    public val zeroMeasuredCount: Int,
    public val unmeasuredCount: Int,
    public val restrictedCount: Int,
    public val mediaCount: Int,
    public val unknownCount: Int,
    public val shareOfAxis: Double?,
)

/** Subclass summary derived from contiguous entries under its parent group. */
public data class ContextAxisSubclassView(
    public val kind: ContextAxisSubclassKind,
    public val label: String,
    public val range: ContextAxisEntryRange,
    public val massStart: Long,
    public val massEnd: Long,
    public val measuredTokens: Long,
    public val itemCount: Int,
    public val zeroMeasuredCount: Int,
    public val unmeasuredCount: Int,
    public val shareOfAxis: Double?,
) {
    public val parentGroup: ContextAxisParentGroupKind
        get() = kind.parentGroup
}

/**
 * Immutable renderer-safe axis snapshot built once per accepted directory + prefix combination.
 *
 * Keeps internal prefix-sum arrays and geometry indices encapsulated inside `commonMain` while
 * exposing identical read-only projections to Web and TUI renderers.
 */
public interface ContextAxisViewSnapshot {
    public val meterId: String
    public val runner: ContextRunnerKind
    public val cut: ContextCompactionCut?
    public val clientVersion: String?
    public val entries: List<ContextAxisEntryView>
    public val prefixEntryCount: Int
    public val historyEntryCount: Int
    public val prefixMeasuredTokens: Long
    public val historyMeasuredTokens: Long
    public val totalMeasuredTokens: Long
    public val zeroMeasuredCount: Int
    public val zeroMarkerCount: Int
    public val restrictedCount: Int
    public val mediaCount: Int
    public val unknownCount: Int
    public val largestEntryIndex: Int?
    public val largestHistoryEntryIndex: Int?
    public val parentGroups: List<ContextAxisParentGroupView>
    public val subclasses: List<ContextAxisSubclassView>

    public val isPartialHistory: Boolean
        get() = cut?.ambiguous == true

    public val unmeasuredCount: Int
        get() = restrictedCount + mediaCount + unknownCount

    public val zeroAreaCount: Int
        get() = zeroMeasuredCount + zeroMarkerCount + unmeasuredCount

    public val hasMeasuredTokens: Boolean
        get() = totalMeasuredTokens > 0L
}

/** High-precision mass offset (`whole + fraction`, `fraction in [0.0, 1.0)`). */
public data class ContextAxisMassOffset(
    public val whole: Long,
    public val fraction: Double = 0.0,
) : Comparable<ContextAxisMassOffset> {
    init {
        require(whole >= 0L) { "ContextAxisMassOffset.whole must be non-negative: $whole." }
        require(fraction.isFinite() && fraction >= 0.0 && fraction < 1.0) {
            "ContextAxisMassOffset.fraction must be finite and in [0.0, 1.0): $fraction."
        }
    }

    override fun compareTo(other: ContextAxisMassOffset): Int {
        whole.compareTo(other.whole).let { if (it != 0) return it }
        return fraction.compareTo(other.fraction)
    }

    public companion object {
        public val Zero: ContextAxisMassOffset = ContextAxisMassOffset(0L, 0.0)
    }
}

/** Normalized DOM WheelEvent `deltaMode` for Web wheel math without DOM coupling. */
public enum class ContextAxisWheelMode {
    Pixel,
    Line,
    Page,
}

/** Pure zoom/pan viewport over `[0, totalMass]` shared by Web and TUI renderers. */
public data class ContextAxisViewportState(
    public val totalMass: Long,
    public val zoom: Double,
    public val from: ContextAxisMassOffset,
    public val visibleSpan: Double,
) {
    init {
        require(totalMass >= 0L) { "ContextAxisViewportState.totalMass must be non-negative: $totalMass." }
        require(zoom.isFinite() && zoom >= 1.0) { "ContextAxisViewportState.zoom must be finite and >= 1.0: $zoom." }
        require(visibleSpan.isFinite() && visibleSpan >= 0.0) {
            "ContextAxisViewportState.visibleSpan must be finite and non-negative: $visibleSpan."
        }
    }

    public val canZoomOrPan: Boolean
        get() = totalMass > 1L

    public val isFit: Boolean
        get() = !canZoomOrPan || zoom <= 1.0

    public companion object {
        public fun fit(totalMass: Long): ContextAxisViewportState {
            val safe = totalMass.coerceAtLeast(0L)
            return ContextAxisViewportState(
                totalMass = safe,
                zoom = 1.0,
                from = ContextAxisMassOffset.Zero,
                visibleSpan = safe.toDouble(),
            )
        }
    }
}

/** Result of one zoom, pan, or wheel gesture on [ContextAxisViewportState]. */
public data class ContextAxisViewportStep(
    public val viewport: ContextAxisViewportState,
    public val consumed: Boolean,
    public val changed: Boolean,
)

/** Proportional palette share inside a dense cluster for Web pixel blending or TUI hatch choice. */
public data class ContextAxisClusterColorShare(
    public val paletteKey: ContextAxisPaletteKey,
    public val measuredTokens: Long,
    public val shareOfCluster: Double,
)

/**
 * True proportional positive-mass color band using exact `top` and `bottom` coordinates with
 * zero minimum-height inflation.
 */
public sealed interface ContextAxisBandView {
    public val top: Double
    public val bottom: Double
    public val range: ContextAxisEntryRange
    public val measuredTokens: Long
    public val shareOfAxis: Double?

    public data class SingleItem(
        public val entryIndex: Int,
        public val paletteKey: ContextAxisPaletteKey,
        override val top: Double,
        override val bottom: Double,
        override val measuredTokens: Long,
        override val shareOfAxis: Double?,
    ) : ContextAxisBandView {
        override val range: ContextAxisEntryRange
            get() = ContextAxisEntryRange(entryIndex, entryIndex + 1)
    }

    public data class DenseCluster(
        override val range: ContextAxisEntryRange,
        override val top: Double,
        override val bottom: Double,
        override val measuredTokens: Long,
        override val shareOfAxis: Double?,
        public val positiveCount: Int,
        public val zeroAreaCount: Int,
        public val unmeasuredCount: Int,
        public val dominantPaletteKey: ContextAxisPaletteKey,
        public val isMixedColor: Boolean,
        public val colorShares: List<ContextAxisClusterColorShare>,
        public val rangeSummaryLabel: String,
    ) : ContextAxisBandView
}

/** Separate edge notch marker for zero-area entries (never inflates color-band height). */
public data class ContextAxisNotchView(
    public val anchorY: Double,
    public val hitTop: Double,
    public val hitBottom: Double,
    public val range: ContextAxisEntryRange,
    public val zeroMeasuredCount: Int,
    public val zeroMarkerCount: Int,
    public val restrictedCount: Int,
    public val mediaCount: Int,
    public val unknownCount: Int,
    public val summaryLabel: String,
) {
    public val count: Int
        get() = range.count

    public val unmeasuredCount: Int
        get() = restrictedCount + mediaCount + unknownCount
}

/** True proportional color bands paired with separate zero-area notch markers for one viewport. */
public data class ContextAxisBandProjection(
    public val axisHeight: Double,
    public val visibleEntryStartInclusive: Int,
    public val visibleEntryEndExclusive: Int,
    public val bands: List<ContextAxisBandView>,
    public val notches: List<ContextAxisNotchView>,
) {
    public val isEmpty: Boolean
        get() = visibleEntryStartInclusive >= visibleEntryEndExclusive
}

/** Hit-test outcome on the color-band / edge-notch track. */
public sealed interface ContextAxisTrackHit {
    public val range: ContextAxisEntryRange
    public val anchorY: Double

    public data class Band(public val band: ContextAxisBandView) : ContextAxisTrackHit {
        override val range: ContextAxisEntryRange get() = band.range
        override val anchorY: Double get() = (band.top + band.bottom) * 0.5
    }

    public data class Notch(public val notch: ContextAxisNotchView) : ContextAxisTrackHit {
        override val range: ContextAxisEntryRange get() = notch.range
        override val anchorY: Double get() = notch.anchorY
    }
}

/** Semantic identity of one side callout label placed outside the color-band track. */
public sealed interface ContextAxisSideLabelKind {
    public data class ParentGroup(public val summary: ContextAxisParentGroupView) : ContextAxisSideLabelKind
    public data class Subclass(public val summary: ContextAxisSubclassView) : ContextAxisSideLabelKind
    public data class SingleItem(public val entryIndex: Int) : ContextAxisSideLabelKind
}

/**
 * Side callout hit rectangle paired with its color-band [anchorY] for leader-line drawing.
 * Hit height (`labelBottom - labelTop >= labelRowHeight`) stays decoupled from color-band height.
 */
public data class ContextAxisSideLabelView(
    public val kind: ContextAxisSideLabelKind,
    public val title: String,
    public val metricsLabel: String,
    public val accessibilityLabel: String,
    public val range: ContextAxisEntryRange,
    public val anchorY: Double,
    public val labelTop: Double,
    public val labelBottom: Double,
    public val measuredTokens: Long,
    public val shareOfAxis: Double?,
    public val itemCount: Int,
    public val unmeasuredCount: Int,
    public val isPinned: Boolean,
)

/** Complete side-label layout strictly separated from [ContextAxisBandProjection]. */
public data class ContextAxisSideLabelProjection(
    public val axisHeight: Double,
    public val labels: List<ContextAxisSideLabelView>,
)

/** Builds an immutable [ContextAxisViewSnapshot] backed by the pure geometry engine. */
public expect fun buildContextAxisViewSnapshot(
    savedPrefix: ContextSavedPrefix,
    cut: ContextCompactionCut?,
    historyItems: List<ContextAxisItem>,
    meterId: String = ContextInspectionContract.MeterId,
    templates: ContextAxisTemplateWeights? = null,
    currentSources: ContextAxisWorkspaceSources? = null,
): ContextAxisViewSnapshot

/** Projects true proportional color bands and separate edge notches for [viewport] onto `[0, axisHeight]`. */
public expect fun ContextAxisViewSnapshot.projectAxisBands(
    viewport: ContextAxisViewportState,
    axisHeight: Double,
    minStandaloneHeight: Double = 1.0,
    notchHitHalfSpan: Double = 3.0,
): ContextAxisBandProjection

/** Hit-tests [projection] using exact `top`/`bottom` coordinates (standalone bands take priority over edge notches). */
public expect fun hitTestContextAxisProjection(
    projection: ContextAxisBandProjection,
    localY: Double,
): ContextAxisTrackHit?

/** Computes non-overlapping side-label hit rectangles (`24dp` Web / `1` row TUI) with leader-line anchors. */
public expect fun ContextAxisViewSnapshot.layoutAxisSideLabels(
    viewport: ContextAxisViewportState,
    bandProjection: ContextAxisBandProjection,
    labelRowHeight: Double,
    activeHoveredEntryIndex: Int? = null,
    preferSubclassesWhenZoomed: Boolean = false,
): ContextAxisSideLabelProjection

/** Hit-tests the separate side-label hit column at [localY]. */
public expect fun hitTestContextAxisSideLabels(
    projection: ContextAxisSideLabelProjection,
    localY: Double,
): ContextAxisSideLabelView?

/** Steps one item forward or backward strictly inside [range], returning `null` at bounds. */
public expect fun stepContextAxisEntryInRange(
    range: ContextAxisEntryRange,
    currentEntryIndex: Int,
    forward: Boolean,
): Int?

/** Pointer-anchored zoom around `anchorRatio in [0, 1]`. */
public expect fun zoomContextAxisViewportAtAnchor(
    viewport: ContextAxisViewportState,
    zoomFactor: Double,
    anchorRatio: Double,
    consumeAtLimit: Boolean = true,
): ContextAxisViewportStep

/** Center-anchored `±` button zoom (`2x` in / `0.5x` out). */
public expect fun zoomContextAxisViewportByButton(
    viewport: ContextAxisViewportState,
    zoomIn: Boolean,
): ContextAxisViewportStep

/** Pans the viewport by [deltaFractionOfView] of the current visible span `V`. */
public expect fun panContextAxisViewportByFraction(
    viewport: ContextAxisViewportState,
    deltaFractionOfView: Double,
): ContextAxisViewportStep

/** Applies pointer drag displacement [pointerDeltaY] on an axis of height [axisHeight]. */
public expect fun applyContextAxisViewportDragPan(
    viewport: ContextAxisViewportState,
    pointerDeltaY: Double,
    axisHeight: Double,
): ContextAxisViewportStep

/** Web native wheel normalization (`deltaMode` + `H = layoutHeightPx / density` + pure Ctrl exponential zoom). */
public expect fun applyContextAxisViewportWebWheel(
    viewport: ContextAxisViewportState,
    deltaY: Double,
    deltaMode: ContextAxisWheelMode,
    localYPx: Double,
    layoutHeightPx: Double,
    density: Double,
    ctrlPressed: Boolean,
    hasOtherModifiers: Boolean,
    isDragging: Boolean,
): ContextAxisViewportStep

/** TUI wheel normalization (`min(3, H)/H` pan + `1.25x` pure Ctrl zoom at `(localRow + 0.5) / H`). */
public expect fun applyContextAxisViewportTuiWheel(
    viewport: ContextAxisViewportState,
    wheelUp: Boolean,
    localRow: Int,
    axisHeightRows: Int,
    ctrlPressed: Boolean,
    hasOtherModifiers: Boolean,
    isDragging: Boolean,
): ContextAxisViewportStep
