package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.ContextAxisItem
import io.github.stream29.kodex.agentstorage.contract.ContextAxisSection
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextFieldStatus
import io.github.stream29.kodex.agentstorage.contract.ContextHistoryKey
import io.github.stream29.kodex.agentstorage.contract.ContextInspectionContract
import io.github.stream29.kodex.agentstorage.contract.ContextItemKind
import io.github.stream29.kodex.agentstorage.contract.ContextItemMeasure
import io.github.stream29.kodex.agentstorage.contract.ContextMediaCategory
import io.github.stream29.kodex.agentstorage.contract.ContextRestrictedReason
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextSavedPrefix
import io.github.stream29.kodex.agentstorage.contract.ContextSettingField
import io.github.stream29.kodex.agentstorage.contract.ContextSourceGroup
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlin.math.max
import kotlin.math.min

/** Approved local client-version fixed templates rendered on the prefix portion of the axis. */
internal enum class ContextLocalTemplateKind {
    KodexCli,
    BuiltInRuntime,
    AcpRuntime,
}

/** Safe category for current workspace sources (mirrors A73 `ContextSourceKind` without `:rpc-routes` coupling). */
internal enum class ContextCurrentSourceCategory {
    Skill,
    AgentsMd,
}

/** Pre-measured local template weights supplied by U4 once `:agent-core-context-settings` is wired. */
internal data class ContextLocalTemplateWeights(
    val cliEstimatedTokens: Long,
    val runtimeEstimatedTokens: Long,
) {
    init {
        require(cliEstimatedTokens >= 0L) {
            "cliEstimatedTokens must be non-negative: $cliEstimatedTokens."
        }
        require(runtimeEstimatedTokens >= 0L) {
            "runtimeEstimatedTokens must be non-negative: $runtimeEstimatedTokens."
        }
    }
}

/** Measurement status of one A73 current-workspace source item. */
internal sealed interface ContextCurrentSourceMeasure {
    data class Measured(val estimatedTokens: Long) : ContextCurrentSourceMeasure {
        init {
            require(estimatedTokens >= 0L) {
                "Estimated tokens must be non-negative: $estimatedTokens."
            }
        }
    }

    data class Restricted(val reason: ContextRestrictedReason) : ContextCurrentSourceMeasure
}

/** One ordered A73 source entry projected into pure geometry without paths, names, or bodies. */
internal data class ContextCurrentSourceEntry(
    val index: Int,
    val category: ContextCurrentSourceCategory,
    val measure: ContextCurrentSourceMeasure,
) {
    init {
        require(index >= 0) { "ContextCurrentSourceEntry.index must be non-negative: $index." }
    }
}

/**
 * Validated, snapshot-matched current workspace sources for merging into the prefix portion of
 * the axis. Callers must only supply sources whose Agent, revertClock, runner, settingsPosition,
 * meterId, and snapshot validity match the active history axis.
 */
internal data class ContextCurrentSourcesInput(
    val settingsPosition: HistoryPosition,
    val runner: ContextRunnerKind,
    val meterId: String,
    val items: List<ContextCurrentSourceEntry>,
)

/** Top-level semantic parent groups always surfaced in Fit when present (`CI-R14c`). */
internal enum class ContextAxisParentGroup {
    ContextInjectionPrefix,
    CompactionPrefix,
}

/** Fine-grained semantic subclasses revealed under zoom (`pre-cost.md` L95). */
internal enum class ContextAxisSubclass(val parentGroup: ContextAxisParentGroup) {
    SavedInstructions(ContextAxisParentGroup.ContextInjectionPrefix),
    KodexCli(ContextAxisParentGroup.ContextInjectionPrefix),
    Runtime(ContextAxisParentGroup.ContextInjectionPrefix),
    AgentIdentity(ContextAxisParentGroup.ContextInjectionPrefix),
    Skills(ContextAxisParentGroup.ContextInjectionPrefix),
    AgentsMd(ContextAxisParentGroup.ContextInjectionPrefix),
    WorkingDirectory(ContextAxisParentGroup.ContextInjectionPrefix),
    RetainedHistory(ContextAxisParentGroup.CompactionPrefix),
    Handoff(ContextAxisParentGroup.CompactionPrefix),
    Summary(ContextAxisParentGroup.CompactionPrefix),
    NativeArtifact(ContextAxisParentGroup.CompactionPrefix),
}

/** Visual color/source bucket used for single bars and dense cluster blending. */
internal enum class ContextAxisColorKey {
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
 * Strict domain-separated key for every entry on the unified axis.
 * Never mixes history keys, saved-setting keys, local template keys, identity markers, or A73 indices.
 */
internal sealed interface ContextAxisEntryKey {
    data class SavedSetting(
        val position: HistoryPosition,
        val field: ContextSettingField,
    ) : ContextAxisEntryKey

    data class LocalTemplate(
        val template: ContextLocalTemplateKind,
    ) : ContextAxisEntryKey

    data object AgentIdentity : ContextAxisEntryKey

    data class CurrentSource(
        val index: Int,
        val category: ContextCurrentSourceCategory,
    ) : ContextAxisEntryKey

    data class HistoryItem(
        val key: ContextHistoryKey,
        val kind: ContextItemKind,
    ) : ContextAxisEntryKey
}

/**
 * Weight classification preserving strict separation among:
 * - positive measured tokens (`Measured(t > 0)`),
 * - genuine zero measured text (`Measured(0L)`),
 * - explicit zero-area structural marker (`ZeroMarker`, e.g. Agent Identity),
 * - unmeasured placeholders (`Restricted`, `Media`, `Unknown`).
 */
internal sealed interface ContextAxisEntryWeight {
    /** Mass contributed to the axis denominator (`0L` for genuine zero, marker, and unmeasured). */
    val mass: Long

    /** True iff this entry is genuinely measured (including `Measured(0L)`). */
    val isMeasured: Boolean

    /** True iff weight was withheld/not inferred (`Restricted`, `Media`, or `Unknown`). */
    val isUnmeasured: Boolean

    data class Measured(val estimatedTokens: Long) : ContextAxisEntryWeight {
        init {
            require(estimatedTokens >= 0L) { "Measured tokens must be non-negative: $estimatedTokens." }
        }

        override val mass: Long get() = estimatedTokens
        override val isMeasured: Boolean get() = true
        override val isUnmeasured: Boolean get() = false
    }

    data object ZeroMarker : ContextAxisEntryWeight {
        override val mass: Long get() = 0L
        override val isMeasured: Boolean get() = false
        override val isUnmeasured: Boolean get() = false
    }

    data class Restricted(val reason: ContextRestrictedReason) : ContextAxisEntryWeight {
        override val mass: Long get() = 0L
        override val isMeasured: Boolean get() = false
        override val isUnmeasured: Boolean get() = true
    }

    data class Media(val category: ContextMediaCategory) : ContextAxisEntryWeight {
        override val mass: Long get() = 0L
        override val isMeasured: Boolean get() = false
        override val isUnmeasured: Boolean get() = true
    }

    data object Unknown : ContextAxisEntryWeight {
        override val mass: Long get() = 0L
        override val isMeasured: Boolean get() = false
        override val isUnmeasured: Boolean get() = true
    }
}

/** One entry in the unified ordered axis (`entries[index]`). */
internal data class ContextAxisEntry(
    val index: Int,
    val key: ContextAxisEntryKey,
    val parentGroup: ContextAxisParentGroup?,
    val subclass: ContextAxisSubclass?,
    val colorKey: ContextAxisColorKey,
    val weight: ContextAxisEntryWeight,
    val massStart: Long,
    val massEnd: Long,
    val baseName: String,
    val occurrenceOrdinal: Int,
) {
    init {
        require(occurrenceOrdinal >= 1) {
            "ContextAxisEntry.occurrenceOrdinal must be >= 1: $occurrenceOrdinal."
        }
    }

    val isPrefix: Boolean
        get() = parentGroup == ContextAxisParentGroup.ContextInjectionPrefix

    val isZeroArea: Boolean
        get() = massEnd == massStart
}

/** Half-open contiguous entry index range `[startInclusive, endExclusive)` constraining hover scrolling. */
internal data class ContextAxisHoverBounds(
    val startInclusive: Int,
    val endExclusive: Int,
) {
    init {
        require(startInclusive >= 0 && startInclusive < endExclusive) {
            "Invalid ContextAxisHoverBounds: [$startInclusive, $endExclusive)."
        }
    }

    val count: Int
        get() = endExclusive - startInclusive

    operator fun contains(entryIndex: Int): Boolean =
        entryIndex in startInclusive until endExclusive

    fun clamp(entryIndex: Int): Int =
        entryIndex.coerceIn(startInclusive, endExclusive - 1)
}

/** Exact full-group summary derived from the complete ordered axis (never recomputed from zoomed slices). */
internal data class ContextAxisParentGroupSummary(
    val group: ContextAxisParentGroup,
    val bounds: ContextAxisHoverBounds,
    val massStart: Long,
    val massEnd: Long,
    val measuredTokens: Long,
    val itemCount: Int,
    val zeroMeasuredCount: Int,
    val unmeasuredCount: Int,
    val restrictedCount: Int,
    val mediaCount: Int,
    val unknownCount: Int,
    val shareOfAxis: Double?,
)

/** Exact subclass summary derived from contiguous entries under its [parentGroup]. */
internal data class ContextAxisSubclassSummary(
    val subclass: ContextAxisSubclass,
    val bounds: ContextAxisHoverBounds,
    val massStart: Long,
    val massEnd: Long,
    val measuredTokens: Long,
    val itemCount: Int,
    val zeroMeasuredCount: Int,
    val unmeasuredCount: Int,
    val shareOfAxis: Double?,
) {
    val parentGroup: ContextAxisParentGroup
        get() = subclass.parentGroup
}

/**
 * Complete host-independent unified single-axis model (`W = P + H`) backed by structural-sharing
 * persistent vectors and small per-base-name counts for O(log N) binary search, O(Δ) trailing
 * Direct appends, rendering, zooming, hit testing, and bounded hover navigation (§3.1).
 */
internal class ContextAxisModel(
    val meterId: String,
    val runner: ContextRunnerKind,
    val cut: ContextCompactionCut?,
    val entries: PersistentList<ContextAxisEntry>,
    val prefixEntryCount: Int,
    val historyEntryCount: Int,
    val prefixMeasuredTokens: Long,
    val historyMeasuredTokens: Long,
    val totalMeasuredTokens: Long,
    val zeroMeasuredCount: Int,
    val zeroMarkerCount: Int,
    val restrictedCount: Int,
    val mediaCount: Int,
    val unknownCount: Int,
    val largestEntryIndex: Int?,
    val largestHistoryEntryIndex: Int?,
    val parentGroups: List<ContextAxisParentGroupSummary>,
    val subclasses: List<ContextAxisSubclassSummary>,
    val baseNameCounts: PersistentMap<String, Int>,
    internal val baseNameOf: (ContextAxisEntryKey, ContextAxisSubclass?) -> String = ::defaultContextAxisEntryBaseName,
) {
    val isPartialHistory: Boolean
        get() = cut?.ambiguous == true

    val unmeasuredCount: Int
        get() = restrictedCount + mediaCount + unknownCount

    val zeroAreaCount: Int
        get() = zeroMeasuredCount + zeroMarkerCount + unmeasuredCount

    val hasMeasuredTokens: Boolean
        get() = totalMeasuredTokens > 0L

    /** Full-axis share of [measuredTokens] against `W = totalMeasuredTokens`, or `null` when `W == 0`. */
    fun shareOfAxis(measuredTokens: Long): Double? =
        computeAxisShare(measuredTokens, totalMeasuredTokens)

    /** Total number of entries on the full axis currently sharing [baseName]. */
    fun baseNameCount(baseName: String): Int = baseNameCounts[baseName] ?: 0

    /**
     * Derives the concise display label for [entry] against this model's current [baseNameCounts].
     * Appends `#<occurrenceOrdinal>` if and only if at least 2 entries on the axis share
     * [ContextAxisEntry.baseName], so the original first item becomes `#1` once a second matching
     * item is appended (§3.1, §6).
     */
    fun displayLabelFor(entry: ContextAxisEntry): String =
        if (baseNameCount(entry.baseName) >= 2) {
            "${entry.baseName} #${entry.occurrenceOrdinal}"
        } else {
            entry.baseName
        }

    /** Derives the concise display label for `entries[entryIndex]` on demand without mapping all entries. */
    fun displayLabelAt(entryIndex: Int): String = displayLabelFor(entries[entryIndex])

    /**
     * Returns `true` iff every item in `historyItems[fromIndex until historyItems.size]` is a
     * trailing [ContextAxisSection.Direct] item eligible for incremental [appendDirectEntries].
     */
    fun canAppendDirectEntries(
        historyItems: List<ContextAxisItem>,
        fromIndex: Int = historyEntryCount,
    ): Boolean {
        if (fromIndex < 0 || fromIndex > historyItems.size) return false
        for (i in fromIndex until historyItems.size) {
            if (historyItems[i].section != ContextAxisSection.Direct) return false
        }
        return true
    }

    /**
     * Incrementally appends trailing [ContextAxisSection.Direct] history items starting at
     * [fromIndex] (defaults to `0` for a tail-only list, or pass `historyEntryCount` with the full
     * `historyItems` list to avoid slicing).
     *
     * Reuses prior [PersistentList] entry nodes and their `[massStart, massEnd]` intervals, reuses
     * prefix parent-group and subclass bounds and absolute statistics without rescanning entries,
     * and incrementally continues saturating totals, category counts, first-come largest indices,
     * and [baseNameCounts] via the same `appendEntry` path as [buildContextAxisModel] (§3.1).
     */
    fun appendDirectEntries(
        newEntries: List<ContextAxisItem>,
        fromIndex: Int = 0,
    ): ContextAxisModel {
        require(fromIndex in 0..newEntries.size) {
            "fromIndex=$fromIndex out of bounds for newEntries.size=${newEntries.size}."
        }
        val appendCount = newEntries.size - fromIndex
        if (appendCount == 0) return this

        for (i in fromIndex until newEntries.size) {
            require(newEntries[i].section == ContextAxisSection.Direct) {
                "appendDirectEntries only accepts Direct items, got ${newEntries[i].section} at index $i."
            }
        }

        val accumulator = ContextAxisAccumulator(
            entriesBuilder = entries.builder(),
            baseNameCountsBuilder = baseNameCounts.builder(),
            baseNameOf = baseNameOf,
            runningMass = totalMeasuredTokens,
            prefixMeasured = prefixMeasuredTokens,
            historyMeasured = historyMeasuredTokens,
            zeroMeasured = zeroMeasuredCount,
            zeroMarkers = zeroMarkerCount,
            restricted = restrictedCount,
            media = mediaCount,
            unknown = unknownCount,
            largestIndex = largestEntryIndex,
            largestMass = largestEntryIndex?.let { entries[it].weight.mass } ?: 0L,
            largestHistoryIndex = largestHistoryEntryIndex,
            largestHistoryMass = largestHistoryEntryIndex?.let { entries[it].weight.mass } ?: 0L,
        )
        for (i in fromIndex until newEntries.size) {
            accumulator.appendDirectHistoryItem(newEntries[i])
        }

        val nextTotalMeasured = accumulator.runningMass
        return ContextAxisModel(
            meterId = meterId,
            runner = runner,
            cut = cut,
            entries = accumulator.buildEntries(),
            prefixEntryCount = prefixEntryCount,
            historyEntryCount = historyEntryCount + appendCount,
            prefixMeasuredTokens = accumulator.prefixMeasured,
            historyMeasuredTokens = accumulator.historyMeasured,
            totalMeasuredTokens = nextTotalMeasured,
            zeroMeasuredCount = accumulator.zeroMeasured,
            zeroMarkerCount = accumulator.zeroMarkers,
            restrictedCount = accumulator.restricted,
            mediaCount = accumulator.media,
            unknownCount = accumulator.unknown,
            largestEntryIndex = accumulator.largestIndex,
            largestHistoryEntryIndex = accumulator.largestHistoryIndex,
            parentGroups = reuseParentGroupsForTotal(parentGroups, totalMeasuredTokens, nextTotalMeasured),
            subclasses = reuseSubclassesForTotal(subclasses, totalMeasuredTokens, nextTotalMeasured),
            baseNameCounts = accumulator.buildBaseNameCounts(),
            baseNameOf = baseNameOf,
        )
    }

    /**
     * Binary search for the half-open index range `[startInclusive, endExclusive)` of all entries
     * intersecting `[viewFrom, viewEnd]` (positive items: `hi > viewFrom && lo < viewEnd`;
     * zero-area items: closed `viewFrom <= pos <= viewEnd`).
     */
    fun intersectingEntryRange(viewport: ContextAxisViewport): IntRange {
        if (entries.isEmpty()) return IntRange.EMPTY
        if (totalMeasuredTokens == 0L) return entries.indices

        val viewStart = viewport.from
        val viewEnd = viewport.endMass

        val first = findFirstIntersecting(viewStart)
        if (first >= entries.size) return IntRange.EMPTY
        val last = findLastIntersecting(viewEnd)
        if (last < first) return IntRange.EMPTY
        return first..last
    }

    /**
     * First entry `i` such that `entries[i]` could intersect `[viewStart, +inf)`:
     * - positive item (`massEnd > massStart`): `massEnd > viewStart`
     * - zero-area item (`massEnd == massStart`): `massEnd >= viewStart`
     */
    private fun findFirstIntersecting(viewStart: AxisMassPosition): Int {
        var low = 0
        var high = entries.size
        while (low < high) {
            val mid = (low + high) ushr 1
            val entry = entries[mid]
            val beforeStart = if (entry.isZeroArea) {
                compareMassToPosition(entry.massEnd, viewStart) < 0
            } else {
                compareMassToPosition(entry.massEnd, viewStart) <= 0
            }
            if (beforeStart) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }

    /**
     * Last entry `i` such that `entries[i]` could intersect `(-inf, viewEnd]`:
     * - positive item (`massEnd > massStart`): `massStart < viewEnd`
     * - zero-area item (`massEnd == massStart`): `massStart <= viewEnd`
     */
    private fun findLastIntersecting(viewEnd: AxisMassPosition): Int {
        var low = 0
        var high = entries.size
        while (low < high) {
            val mid = (low + high) ushr 1
            val entry = entries[mid]
            val afterEnd = if (entry.isZeroArea) {
                compareMassToPosition(entry.massStart, viewEnd) > 0
            } else {
                compareMassToPosition(entry.massStart, viewEnd) >= 0
            }
            if (afterEnd) {
                high = mid
            } else {
                low = mid + 1
            }
        }
        return low - 1
    }
}

/** Proportional color share within a dense positive-mass cluster for pixel/row color blending. */
internal data class ContextAxisSourceShare(
    val colorKey: ContextAxisColorKey,
    val measuredTokens: Long,
    val shareOfCluster: Double,
)

/**
 * True proportional positive-mass color-band geometry projected for the current viewport.
 *
 * Uses exact `top` and `bottom` coordinates with ZERO artificial minimum height inflation.
 */
internal sealed interface ContextAxisColorBand {
    val top: Double
    val bottom: Double
    val bounds: ContextAxisHoverBounds
    val measuredTokens: Long
    val shareOfAxis: Double?

    /** Single standalone positive-mass item whose true span meets `minStandaloneHeight`. */
    data class SingleItem(
        val entryIndex: Int,
        val colorKey: ContextAxisColorKey,
        override val top: Double,
        override val bottom: Double,
        override val measuredTokens: Long,
        override val shareOfAxis: Double?,
    ) : ContextAxisColorBand {
        override val bounds: ContextAxisHoverBounds
            get() = ContextAxisHoverBounds(entryIndex, entryIndex + 1)
    }

    /**
     * Contiguous run of sub-threshold positive items (and any interspersed zero-area items inside
     * the same contiguous index span) aggregated locally without losing original order.
     */
    data class DenseCluster(
        override val bounds: ContextAxisHoverBounds,
        override val top: Double,
        override val bottom: Double,
        override val measuredTokens: Long,
        override val shareOfAxis: Double?,
        val positiveCount: Int,
        val zeroAreaCount: Int,
        val unmeasuredCount: Int,
        val dominantColorKey: ContextAxisColorKey,
        val isMixedColor: Boolean,
        val sourceShares: List<ContextAxisSourceShare>,
    ) : ContextAxisColorBand
}

/**
 * Edge notch cluster for zero-area entries (genuine zero text, identity marker, restricted,
 * media, unknown) kept strictly separate from positive color-band area.
 */
internal data class ContextAxisNotchCluster(
    val anchorY: Double,
    val hitTop: Double,
    val hitBottom: Double,
    val bounds: ContextAxisHoverBounds,
    val zeroMeasuredCount: Int,
    val zeroMarkerCount: Int,
    val restrictedCount: Int,
    val mediaCount: Int,
    val unknownCount: Int,
) {
    val count: Int
        get() = bounds.count

    val unmeasuredCount: Int
        get() = restrictedCount + mediaCount + unknownCount
}

/** Projected band + notch geometry for one viewport and axis height. */
internal data class ContextAxisBandLayout(
    val axisHeight: Double,
    val visibleEntryRange: IntRange,
    val bands: List<ContextAxisColorBand>,
    val notches: List<ContextAxisNotchCluster>,
)

/** Result of hit-testing the color-band track at `localY`. */
internal sealed interface ContextAxisHitResult {
    val bounds: ContextAxisHoverBounds
    val anchorY: Double

    data class Band(val band: ContextAxisColorBand) : ContextAxisHitResult {
        override val bounds: ContextAxisHoverBounds get() = band.bounds
        override val anchorY: Double get() = (band.top + band.bottom) * 0.5
    }

    data class Notch(val notch: ContextAxisNotchCluster) : ContextAxisHitResult {
        override val bounds: ContextAxisHoverBounds get() = notch.bounds
        override val anchorY: Double get() = notch.anchorY
    }
}

/** Semantic identity of one side callout label placed outside the color-band track. */
internal sealed interface ContextAxisSideLabelTarget {
    data class ParentGroup(val summary: ContextAxisParentGroupSummary) : ContextAxisSideLabelTarget
    data class Subclass(val summary: ContextAxisSubclassSummary) : ContextAxisSideLabelTarget
    data class SingleItem(val entryIndex: Int) : ContextAxisSideLabelTarget
}

/**
 * One non-overlapping side-label hit rectangle paired with its true color-band [anchorY] for
 * leader-line rendering. Label hit height (`labelBottom - labelTop >= labelRowHeight`) never
 * inflates the color band itself.
 */
internal data class ContextAxisSideLabel(
    val target: ContextAxisSideLabelTarget,
    val bounds: ContextAxisHoverBounds,
    val anchorY: Double,
    val labelTop: Double,
    val labelBottom: Double,
    val measuredTokens: Long,
    val shareOfAxis: Double?,
    val itemCount: Int,
    val unmeasuredCount: Int,
    val isPinned: Boolean,
)

/** Complete side-label layout strictly separated from [ContextAxisBandLayout]. */
internal data class ContextAxisSideLabelLayout(
    val axisHeight: Double,
    val labels: List<ContextAxisSideLabel>,
)

/**
 * Resolves the actual base display name for one entry on the axis without occurrence numbering,
 * delegating to the shared presentation labels so `baseNameCounts` always tracks the exact
 * rendered category names (§3.1, §6).
 */
internal fun defaultContextAxisEntryBaseName(
    key: ContextAxisEntryKey,
    subclass: ContextAxisSubclass?,
): String = when (key) {
    is ContextAxisEntryKey.SavedSetting -> when (key.field) {
        ContextSettingField.Instructions -> contextAxisSubclassLabel(ContextAxisSubclassKind.SavedInstructions)
        ContextSettingField.Cwd -> contextAxisSubclassLabel(ContextAxisSubclassKind.WorkingDirectory)
    }
    is ContextAxisEntryKey.LocalTemplate -> when (key.template) {
        ContextLocalTemplateKind.KodexCli -> contextAxisSubclassLabel(ContextAxisSubclassKind.KodexCli)
        ContextLocalTemplateKind.BuiltInRuntime,
        ContextLocalTemplateKind.AcpRuntime,
        -> contextAxisSubclassLabel(ContextAxisSubclassKind.Runtime)
    }
    ContextAxisEntryKey.AgentIdentity -> contextAxisSubclassLabel(ContextAxisSubclassKind.AgentIdentity)
    is ContextAxisEntryKey.CurrentSource -> when (key.category) {
        ContextCurrentSourceCategory.Skill -> "Skill"
        ContextCurrentSourceCategory.AgentsMd -> "AGENTS.md"
    }
    is ContextAxisEntryKey.HistoryItem -> when (subclass) {
        ContextAxisSubclass.Handoff -> contextAxisSubclassLabel(ContextAxisSubclassKind.Handoff)
        ContextAxisSubclass.Summary -> contextAxisSubclassLabel(ContextAxisSubclassKind.Summary)
        ContextAxisSubclass.NativeArtifact -> contextAxisSubclassLabel(ContextAxisSubclassKind.NativeArtifact)
        else -> contextAxisHistoryKindLabel(key.kind)
    }
}

/**
 * Shared incremental entry accumulator used by both full [buildContextAxisModel] and trailing
 * [ContextAxisModel.appendDirectEntries] so mass saturation, category counts, first-come largest
 * entry tracking, base-name counts, and 1-based occurrence ordinals share one exact definition.
 */
private class ContextAxisAccumulator(
    private val entriesBuilder: PersistentList.Builder<ContextAxisEntry>,
    private val baseNameCountsBuilder: PersistentMap.Builder<String, Int>,
    private val baseNameOf: (ContextAxisEntryKey, ContextAxisSubclass?) -> String,
    var runningMass: Long = 0L,
    var prefixMeasured: Long = 0L,
    var historyMeasured: Long = 0L,
    var zeroMeasured: Int = 0,
    var zeroMarkers: Int = 0,
    var restricted: Int = 0,
    var media: Int = 0,
    var unknown: Int = 0,
    var largestIndex: Int? = null,
    var largestMass: Long = 0L,
    var largestHistoryIndex: Int? = null,
    var largestHistoryMass: Long = 0L,
) {
    val entryCount: Int
        get() = entriesBuilder.size

    fun appendEntry(
        key: ContextAxisEntryKey,
        parentGroup: ContextAxisParentGroup?,
        subclass: ContextAxisSubclass?,
        colorKey: ContextAxisColorKey,
        weight: ContextAxisEntryWeight,
        isHistory: Boolean,
    ) {
        val index = entriesBuilder.size
        val mass = weight.mass
        val start = runningMass
        val end = saturatingAdd(start, mass)
        runningMass = end

        if (isHistory) {
            historyMeasured = saturatingAdd(historyMeasured, mass)
        } else {
            prefixMeasured = saturatingAdd(prefixMeasured, mass)
        }
        when (weight) {
            is ContextAxisEntryWeight.Measured -> {
                if (weight.estimatedTokens == 0L) zeroMeasured += 1
            }
            ContextAxisEntryWeight.ZeroMarker -> zeroMarkers += 1
            is ContextAxisEntryWeight.Restricted -> restricted += 1
            is ContextAxisEntryWeight.Media -> media += 1
            ContextAxisEntryWeight.Unknown -> unknown += 1
        }
        if (mass > largestMass) {
            largestMass = mass
            largestIndex = index
        }
        if (isHistory && mass > largestHistoryMass) {
            largestHistoryMass = mass
            largestHistoryIndex = index
        }

        val baseName = baseNameOf(key, subclass)
        val ordinal = (baseNameCountsBuilder[baseName] ?: 0) + 1
        baseNameCountsBuilder[baseName] = ordinal

        entriesBuilder.add(
            ContextAxisEntry(
                index = index,
                key = key,
                parentGroup = parentGroup,
                subclass = subclass,
                colorKey = colorKey,
                weight = weight,
                massStart = start,
                massEnd = end,
                baseName = baseName,
                occurrenceOrdinal = ordinal,
            ),
        )
    }

    fun appendHistoryItem(item: ContextAxisItem) {
        val parentGroup = when (item.section) {
            ContextAxisSection.Retained, ContextAxisSection.Artifact -> ContextAxisParentGroup.CompactionPrefix
            ContextAxisSection.Active, ContextAxisSection.Direct -> null
        }
        val subclass = when (item.section) {
            ContextAxisSection.Retained -> ContextAxisSubclass.RetainedHistory
            ContextAxisSection.Artifact -> when (item.kind) {
                ContextItemKind.CompactionHandoff -> ContextAxisSubclass.Handoff
                ContextItemKind.CompactionSummary -> ContextAxisSubclass.Summary
                ContextItemKind.CompactionNative -> ContextAxisSubclass.NativeArtifact
                else -> null
            }
            ContextAxisSection.Active, ContextAxisSection.Direct -> null
        }
        appendEntry(
            key = ContextAxisEntryKey.HistoryItem(item.key, item.kind),
            parentGroup = parentGroup,
            subclass = subclass,
            colorKey = item.kind.toAxisColorKey(),
            weight = item.measure.toAxisEntryWeight(),
            isHistory = true,
        )
    }

    fun appendDirectHistoryItem(item: ContextAxisItem) {
        appendEntry(
            key = ContextAxisEntryKey.HistoryItem(item.key, item.kind),
            parentGroup = null,
            subclass = null,
            colorKey = item.kind.toAxisColorKey(),
            weight = item.measure.toAxisEntryWeight(),
            isHistory = true,
        )
    }

    fun buildEntries(): PersistentList<ContextAxisEntry> = entriesBuilder.build()

    fun buildBaseNameCounts(): PersistentMap<String, Int> = baseNameCountsBuilder.build()
}

private fun ContextItemKind.toAxisColorKey(): ContextAxisColorKey = when (sourceGroup) {
    ContextSourceGroup.InputEvent -> ContextAxisColorKey.InputEvent
    ContextSourceGroup.Model -> ContextAxisColorKey.Model
    ContextSourceGroup.ToolCall -> ContextAxisColorKey.ToolCall
    ContextSourceGroup.ToolResult -> ContextAxisColorKey.ToolResult
    ContextSourceGroup.OtherTool -> ContextAxisColorKey.OtherTool
    ContextSourceGroup.CheckpointArtifact -> ContextAxisColorKey.CheckpointArtifact
}

private fun ContextItemMeasure.toAxisEntryWeight(): ContextAxisEntryWeight = when (this) {
    is ContextItemMeasure.Measured -> ContextAxisEntryWeight.Measured(estimatedTokens)
    is ContextItemMeasure.Restricted -> ContextAxisEntryWeight.Restricted(reason)
    is ContextItemMeasure.Media -> ContextAxisEntryWeight.Media(category)
    ContextItemMeasure.Unknown -> ContextAxisEntryWeight.Unknown
}

/**
 * Builds the unified single-axis model from the accepted A68 directory, optional pre-measured
 * local template weights, and optional verified A73 current sources.
 *
 * - Built-in prefix order: Saved Instructions (if non-absent) -> Kodex CLI -> Runtime ->
 *   Agent Identity -> A73 sources (Skills / AGENTS.md in manifest order) -> Working Directory.
 * - ACP prefix order: Kodex CLI -> Runtime -> Agent Identity -> A73 remote sources (in manifest
 *   order, where remote AGENTS.md precedes skills); Saved Instructions and Working Directory are
 *   always omitted for ACP.
 * - History order: preserves exact A68 `items` order; `CompactionPrefix` covers ONLY `Retained`
 *   and `Artifact` sections (never `Active` or `Direct`).
 * - A73 sources whose `(settingsPosition, runner, meterId)` do not match `(savedPrefix, meterId)`
 *   are ignored rather than mixed into the axis.
 */
internal fun buildContextAxisModel(
    savedPrefix: ContextSavedPrefix,
    cut: ContextCompactionCut?,
    historyItems: List<ContextAxisItem>,
    meterId: String = ContextInspectionContract.MeterId,
    templates: ContextLocalTemplateWeights? = null,
    currentSources: ContextCurrentSourcesInput? = null,
    baseNameOf: (ContextAxisEntryKey, ContextAxisSubclass?) -> String = ::defaultContextAxisEntryBaseName,
): ContextAxisModel {
    val matchedSources = currentSources?.takeIf { sources ->
        sources.settingsPosition == savedPrefix.settingsPosition &&
            sources.runner == savedPrefix.runner &&
            sources.meterId == meterId
    }

    val accumulator = ContextAxisAccumulator(
        entriesBuilder = persistentListOf<ContextAxisEntry>().builder(),
        baseNameCountsBuilder = persistentMapOf<String, Int>().builder(),
        baseNameOf = baseNameOf,
    )

    fun appendSavedField(field: ContextSettingField, status: ContextFieldStatus, subclass: ContextAxisSubclass) {
        val weight = when (status) {
            ContextFieldStatus.Absent -> return
            is ContextFieldStatus.Readable -> ContextAxisEntryWeight.Measured(status.estimatedTokens)
            is ContextFieldStatus.Restricted -> ContextAxisEntryWeight.Restricted(status.reason)
        }
        accumulator.appendEntry(
            key = ContextAxisEntryKey.SavedSetting(savedPrefix.settingsPosition, field),
            parentGroup = ContextAxisParentGroup.ContextInjectionPrefix,
            subclass = subclass,
            colorKey = ContextAxisColorKey.PrefixSaved,
            weight = weight,
            isHistory = false,
        )
    }

    fun appendCurrentSources() {
        val sources = matchedSources ?: return
        for (source in sources.items) {
            val subclass = when (source.category) {
                ContextCurrentSourceCategory.Skill -> ContextAxisSubclass.Skills
                ContextCurrentSourceCategory.AgentsMd -> ContextAxisSubclass.AgentsMd
            }
            val weight = when (val m = source.measure) {
                is ContextCurrentSourceMeasure.Measured -> ContextAxisEntryWeight.Measured(m.estimatedTokens)
                is ContextCurrentSourceMeasure.Restricted -> ContextAxisEntryWeight.Restricted(m.reason)
            }
            accumulator.appendEntry(
                key = ContextAxisEntryKey.CurrentSource(source.index, source.category),
                parentGroup = ContextAxisParentGroup.ContextInjectionPrefix,
                subclass = subclass,
                colorKey = ContextAxisColorKey.PrefixCurrentSource,
                weight = weight,
                isHistory = false,
            )
        }
    }

    val isAcp = savedPrefix.runner == ContextRunnerKind.Acp
    if (!isAcp) {
        appendSavedField(
            ContextSettingField.Instructions,
            savedPrefix.instructions,
            ContextAxisSubclass.SavedInstructions,
        )
    }
    if (templates != null) {
        accumulator.appendEntry(
            key = ContextAxisEntryKey.LocalTemplate(ContextLocalTemplateKind.KodexCli),
            parentGroup = ContextAxisParentGroup.ContextInjectionPrefix,
            subclass = ContextAxisSubclass.KodexCli,
            colorKey = ContextAxisColorKey.PrefixTemplate,
            weight = ContextAxisEntryWeight.Measured(templates.cliEstimatedTokens),
            isHistory = false,
        )
        val runtimeTemplate = if (isAcp) {
            ContextLocalTemplateKind.AcpRuntime
        } else {
            ContextLocalTemplateKind.BuiltInRuntime
        }
        accumulator.appendEntry(
            key = ContextAxisEntryKey.LocalTemplate(runtimeTemplate),
            parentGroup = ContextAxisParentGroup.ContextInjectionPrefix,
            subclass = ContextAxisSubclass.Runtime,
            colorKey = ContextAxisColorKey.PrefixTemplate,
            weight = ContextAxisEntryWeight.Measured(templates.runtimeEstimatedTokens),
            isHistory = false,
        )
    }
    accumulator.appendEntry(
        key = ContextAxisEntryKey.AgentIdentity,
        parentGroup = ContextAxisParentGroup.ContextInjectionPrefix,
        subclass = ContextAxisSubclass.AgentIdentity,
        colorKey = ContextAxisColorKey.PrefixIdentity,
        weight = ContextAxisEntryWeight.ZeroMarker,
        isHistory = false,
    )
    appendCurrentSources()
    if (!isAcp) {
        appendSavedField(
            ContextSettingField.Cwd,
            savedPrefix.cwd,
            ContextAxisSubclass.WorkingDirectory,
        )
    }

    val prefixEntryCount = accumulator.entryCount

    for (item in historyItems) {
        accumulator.appendHistoryItem(item)
    }

    val entries = accumulator.buildEntries()
    val totalMeasured = accumulator.runningMass
    val parentGroups = buildParentGroupSummaries(entries, totalMeasured)
    val subclasses = buildSubclassSummaries(entries, totalMeasured)

    return ContextAxisModel(
        meterId = meterId,
        runner = savedPrefix.runner,
        cut = cut,
        entries = entries,
        prefixEntryCount = prefixEntryCount,
        historyEntryCount = historyItems.size,
        prefixMeasuredTokens = accumulator.prefixMeasured,
        historyMeasuredTokens = accumulator.historyMeasured,
        totalMeasuredTokens = totalMeasured,
        zeroMeasuredCount = accumulator.zeroMeasured,
        zeroMarkerCount = accumulator.zeroMarkers,
        restrictedCount = accumulator.restricted,
        mediaCount = accumulator.media,
        unknownCount = accumulator.unknown,
        largestEntryIndex = accumulator.largestIndex,
        largestHistoryEntryIndex = accumulator.largestHistoryIndex,
        parentGroups = parentGroups,
        subclasses = subclasses,
        baseNameCounts = accumulator.buildBaseNameCounts(),
        baseNameOf = baseNameOf,
    )
}

/**
 * Projects true proportional color bands and separate zero-area edge notch clusters for [viewport]
 * onto `[0.0, axisHeight]` using O(log N) binary search over [model].
 *
 * - Thin items are never given artificial minimum height; contiguous sub-threshold positive items
 *   synthesize locally into [ContextAxisColorBand.DenseCluster] with exact color-share ratios.
 * - Zero-area entries synthesize into separate [ContextAxisNotchCluster] markers so genuine zero,
 *   identity, restricted, media, and unknown entries remain hoverable without faking area.
 */
internal fun projectContextAxisBands(
    model: ContextAxisModel,
    viewport: ContextAxisViewport,
    axisHeight: Double,
    minStandaloneHeight: Double = 1.0,
    notchHitHalfSpan: Double = 3.0,
): ContextAxisBandLayout {
    if (!axisHeight.isFinite() || axisHeight <= 0.0 || model.entries.isEmpty()) {
        return ContextAxisBandLayout(
            axisHeight = axisHeight.coerceAtLeast(0.0),
            visibleEntryRange = IntRange.EMPTY,
            bands = emptyList(),
            notches = emptyList(),
        )
    }
    val safeStandalone = minStandaloneHeight.coerceAtLeast(0.0)
    val safeNotchHalf = notchHitHalfSpan.coerceAtLeast(0.5)

    if (model.totalMeasuredTokens == 0L) {
        val notch = buildNotchCluster(
            entries = model.entries,
            startInclusive = 0,
            endExclusive = model.entries.size,
            anchorY = 0.0,
            axisHeight = axisHeight,
            hitHalfSpan = safeNotchHalf,
        )
        return ContextAxisBandLayout(
            axisHeight = axisHeight,
            visibleEntryRange = model.entries.indices,
            bands = emptyList(),
            notches = listOf(notch),
        )
    }

    val visibleRange = model.intersectingEntryRange(viewport)
    if (visibleRange.isEmpty()) {
        return ContextAxisBandLayout(
            axisHeight = axisHeight,
            visibleEntryRange = IntRange.EMPTY,
            bands = emptyList(),
            notches = emptyList(),
        )
    }

    val bands = ArrayList<ContextAxisColorBand>()
    val notches = ArrayList<ContextAxisNotchCluster>()

    var denseStart = -1
    var denseEnd = -1
    var denseTop = 0.0
    var denseBottom = 0.0

    var notchStart = -1
    var notchEnd = -1
    var notchAnchorY = 0.0

    fun flushDense() {
        if (denseStart < 0) return
        if (denseEnd - denseStart == 1 && !model.entries[denseStart].isZeroArea) {
            val entry = model.entries[denseStart]
            bands += ContextAxisColorBand.SingleItem(
                entryIndex = denseStart,
                colorKey = entry.colorKey,
                top = denseTop,
                bottom = denseBottom,
                measuredTokens = entry.weight.mass,
                shareOfAxis = model.shareOfAxis(entry.weight.mass),
            )
        } else {
            bands += buildDenseCluster(
                model = model,
                startInclusive = denseStart,
                endExclusive = denseEnd,
                top = denseTop,
                bottom = denseBottom,
            )
        }
        denseStart = -1
        denseEnd = -1
    }

    fun flushNotch() {
        if (notchStart < 0) return
        notches += buildNotchCluster(
            entries = model.entries,
            startInclusive = notchStart,
            endExclusive = notchEnd,
            anchorY = notchAnchorY,
            axisHeight = axisHeight,
            hitHalfSpan = safeNotchHalf,
        )
        notchStart = -1
        notchEnd = -1
    }

    for (i in visibleRange) {
        val entry = model.entries[i]
        if (entry.isZeroArea) {
            val y = viewport.massToAxisCoordinate(entry.massStart, axisHeight)
            if (denseStart >= 0 && y - denseBottom <= safeStandalone) {
                denseEnd = i + 1
                denseBottom = max(denseBottom, y)
            } else {
                flushDense()
                if (notchStart >= 0 && (y - notchAnchorY) <= safeNotchHalf) {
                    notchEnd = i + 1
                } else {
                    flushNotch()
                    notchStart = i
                    notchEnd = i + 1
                    notchAnchorY = y
                }
            }
            continue
        }

        val top = viewport.massToAxisCoordinate(entry.massStart, axisHeight)
        val bottom = viewport.massToAxisCoordinate(entry.massEnd, axisHeight)
        val height = (bottom - top).coerceAtLeast(0.0)
        if (height >= safeStandalone) {
            flushDense()
            flushNotch()
            bands += ContextAxisColorBand.SingleItem(
                entryIndex = i,
                colorKey = entry.colorKey,
                top = top,
                bottom = bottom,
                measuredTokens = entry.weight.mass,
                shareOfAxis = model.shareOfAxis(entry.weight.mass),
            )
        } else {
            flushNotch()
            if (denseStart >= 0 && top - denseBottom <= safeStandalone) {
                denseEnd = i + 1
                denseBottom = max(denseBottom, bottom)
            } else {
                flushDense()
                denseStart = i
                denseEnd = i + 1
                denseTop = top
                denseBottom = bottom
            }
        }
    }
    flushDense()
    flushNotch()

    return ContextAxisBandLayout(
        axisHeight = axisHeight,
        visibleEntryRange = visibleRange,
        bands = bands,
        notches = notches,
    )
}

/**
 * Hit-tests the color-band track at [localY] using actual `top` and `bottom` coordinates.
 *
 * Standalone positive bands retain priority over adjacent edge notches; when [localY] does not
 * land inside a standalone band, dense clusters and zero-area edge notches are checked cleanly.
 */
internal fun hitTestContextAxisTrack(
    layout: ContextAxisBandLayout,
    localY: Double,
): ContextAxisHitResult? {
    if (!localY.isFinite() || localY < 0.0 || localY > layout.axisHeight) return null

    // 1. Standalone positive bands keep priority and are never stolen by adjacent tiny items.
    for (band in layout.bands) {
        if (band is ContextAxisColorBand.SingleItem && localY >= band.top && localY <= band.bottom) {
            return ContextAxisHitResult.Band(band)
        }
    }
    // 2. Dense clusters on their true [top, bottom] span (with minimal touch tolerance if zero-height).
    for (band in layout.bands) {
        if (band is ContextAxisColorBand.DenseCluster && localY >= band.top && localY <= band.bottom) {
            return ContextAxisHitResult.Band(band)
        }
    }
    // 3. Separate zero-area edge notches on their dedicated hit window [hitTop, hitBottom].
    var bestNotch: ContextAxisNotchCluster? = null
    var bestDistance = Double.POSITIVE_INFINITY
    for (notch in layout.notches) {
        if (localY >= notch.hitTop && localY <= notch.hitBottom) {
            val dist = kotlin.math.abs(localY - notch.anchorY)
            if (dist < bestDistance) {
                bestDistance = dist
                bestNotch = notch
            }
        }
    }
    if (bestNotch != null) return ContextAxisHitResult.Notch(bestNotch)
    return null
}

/**
 * Computes non-overlapping side-label hit rectangles (`labelRowHeight`: 24dp on Web, 1 row on TUI)
 * strictly separate from color-band geometry, with exact [ContextAxisSideLabel.anchorY] for leader
 * lines (`CI-R14c` L94–95).
 *
 * Priority:
 * 1. Pinned parent groups intersecting the viewport (always full-group metrics).
 * 2. Pinned largest real single item intersecting the viewport (even when inside a parent group).
 * 3. Active hovered single entry (if provided and visible).
 * 4. When zoomed in (or room permits), visible subclasses (only if present) and remaining standalone
 *    items sorted by descending measured tokens, tie-breaking by original index.
 */
internal fun layoutContextAxisSideLabels(
    model: ContextAxisModel,
    viewport: ContextAxisViewport,
    bandLayout: ContextAxisBandLayout,
    labelRowHeight: Double,
    activeHoveredEntryIndex: Int? = null,
    preferSubclassesWhenZoomed: Boolean = false,
): ContextAxisSideLabelLayout {
    val axisHeight = bandLayout.axisHeight
    if (!axisHeight.isFinite() || axisHeight <= 0.0 ||
        !labelRowHeight.isFinite() || labelRowHeight <= 0.0 ||
        model.entries.isEmpty() ||
        bandLayout.visibleEntryRange.isEmpty()
    ) {
        return ContextAxisSideLabelLayout(axisHeight.coerceAtLeast(0.0), emptyList())
    }

    val maxLabels = (axisHeight / labelRowHeight).toInt().coerceAtLeast(1)
    val candidates = ArrayList<SideLabelCandidate>()
    val visibleFirst = bandLayout.visibleEntryRange.first
    val visibleLast = bandLayout.visibleEntryRange.last
    val yieldParentsToSubclasses = preferSubclassesWhenZoomed && !viewport.isFit

    fun anchorForMassSpan(massStart: Long, massEnd: Long): Double {
        if (model.totalMeasuredTokens == 0L) return 0.0
        val top = viewport.massToAxisCoordinate(massStart, axisHeight)
        val bottom = viewport.massToAxisCoordinate(massEnd, axisHeight)
        return (top + bottom) * 0.5
    }

    // Priority 0 (or 3 when zoomed and yielding to subclasses): visible parent groups with full-group metrics.
    for (group in model.parentGroups) {
        if (group.bounds.endExclusive <= visibleFirst || group.bounds.startInclusive > visibleLast) continue
        candidates += SideLabelCandidate(
            priorityTier = if (yieldParentsToSubclasses) 3 else 0,
            sortMass = group.measuredTokens,
            originalOrder = group.bounds.startInclusive,
            target = ContextAxisSideLabelTarget.ParentGroup(group),
            bounds = group.bounds,
            anchorY = anchorForMassSpan(group.massStart, group.massEnd),
            measuredTokens = group.measuredTokens,
            shareOfAxis = model.shareOfAxis(group.measuredTokens),
            itemCount = group.itemCount,
            unmeasuredCount = group.unmeasuredCount,
            isPinned = !yieldParentsToSubclasses,
        )
    }

    // Priority 1: largest real single item if visible.
    val largestIdx = model.largestEntryIndex
    if (largestIdx != null && largestIdx in bandLayout.visibleEntryRange) {
        val entry = model.entries[largestIdx]
        candidates += SideLabelCandidate(
            priorityTier = 1,
            sortMass = entry.weight.mass,
            originalOrder = largestIdx,
            target = ContextAxisSideLabelTarget.SingleItem(largestIdx),
            bounds = ContextAxisHoverBounds(largestIdx, largestIdx + 1),
            anchorY = anchorForMassSpan(entry.massStart, entry.massEnd),
            measuredTokens = entry.weight.mass,
            shareOfAxis = model.shareOfAxis(entry.weight.mass),
            itemCount = 1,
            unmeasuredCount = if (entry.weight.isUnmeasured) 1 else 0,
            isPinned = true,
        )
    }

    // Priority 2: currently hovered single item if distinct from largest and visible.
    if (activeHoveredEntryIndex != null &&
        activeHoveredEntryIndex != largestIdx &&
        activeHoveredEntryIndex in bandLayout.visibleEntryRange
    ) {
        val entry = model.entries[activeHoveredEntryIndex]
        candidates += SideLabelCandidate(
            priorityTier = 2,
            sortMass = entry.weight.mass,
            originalOrder = activeHoveredEntryIndex,
            target = ContextAxisSideLabelTarget.SingleItem(activeHoveredEntryIndex),
            bounds = ContextAxisHoverBounds(activeHoveredEntryIndex, activeHoveredEntryIndex + 1),
            anchorY = anchorForMassSpan(entry.massStart, entry.massEnd),
            measuredTokens = entry.weight.mass,
            shareOfAxis = model.shareOfAxis(entry.weight.mass),
            itemCount = 1,
            unmeasuredCount = if (entry.weight.isUnmeasured) 1 else 0,
            isPinned = false,
        )
    }

    // Visible subclasses when zoomed in or when space allows drill-down.
    val allowDrillDown = !viewport.isFit || maxLabels > candidates.size + 1
    if (allowDrillDown) {
        val subclassTier = if (yieldParentsToSubclasses) 0 else 3
        for (sub in model.subclasses) {
            if (sub.bounds.endExclusive <= visibleFirst || sub.bounds.startInclusive > visibleLast) continue
            candidates += SideLabelCandidate(
                priorityTier = subclassTier,
                sortMass = sub.measuredTokens,
                originalOrder = sub.bounds.startInclusive,
                target = ContextAxisSideLabelTarget.Subclass(sub),
                bounds = sub.bounds,
                anchorY = anchorForMassSpan(sub.massStart, sub.massEnd),
                measuredTokens = sub.measuredTokens,
                shareOfAxis = model.shareOfAxis(sub.measuredTokens),
                itemCount = sub.itemCount,
                unmeasuredCount = sub.unmeasuredCount,
                isPinned = false,
            )
        }
    }

    // Priority 4: remaining visible standalone items sorted by descending mass, tie-breaking by order.
    for (band in bandLayout.bands) {
        if (band !is ContextAxisColorBand.SingleItem) continue
        if (band.entryIndex == largestIdx || band.entryIndex == activeHoveredEntryIndex) continue
        val entry = model.entries[band.entryIndex]
        candidates += SideLabelCandidate(
            priorityTier = 4,
            sortMass = band.measuredTokens,
            originalOrder = band.entryIndex,
            target = ContextAxisSideLabelTarget.SingleItem(band.entryIndex),
            bounds = band.bounds,
            anchorY = (band.top + band.bottom) * 0.5,
            measuredTokens = band.measuredTokens,
            shareOfAxis = band.shareOfAxis,
            itemCount = 1,
            unmeasuredCount = if (entry.weight.isUnmeasured) 1 else 0,
            isPinned = false,
        )
    }

    candidates.sortWith(
        compareBy<SideLabelCandidate> { it.priorityTier }
            .thenByDescending { it.sortMass }
            .thenBy { it.originalOrder },
    )

    val accepted = ArrayList<ContextAxisSideLabel>(min(candidates.size, maxLabels))
    val placedIntervals = ArrayList<Pair<Double, Double>>(min(candidates.size, maxLabels))

    for (candidate in candidates) {
        if (accepted.size >= maxLabels) break
        val desiredTop = (candidate.anchorY - labelRowHeight * 0.5)
            .coerceIn(0.0, (axisHeight - labelRowHeight).coerceAtLeast(0.0))
        val placedTop = findNonOverlappingTop(
            desiredTop = desiredTop,
            rowHeight = labelRowHeight,
            axisHeight = axisHeight,
            occupied = placedIntervals,
            allowDisplacement = candidate.isPinned,
        ) ?: continue
        val placedBottom = min(axisHeight, placedTop + labelRowHeight)
        placedIntervals += placedTop to placedBottom
        accepted += ContextAxisSideLabel(
            target = candidate.target,
            bounds = candidate.bounds,
            anchorY = candidate.anchorY,
            labelTop = placedTop,
            labelBottom = placedBottom,
            measuredTokens = candidate.measuredTokens,
            shareOfAxis = candidate.shareOfAxis,
            itemCount = candidate.itemCount,
            unmeasuredCount = candidate.unmeasuredCount,
            isPinned = candidate.isPinned,
        )
    }

    accepted.sortBy { it.labelTop }
    return ContextAxisSideLabelLayout(axisHeight = axisHeight, labels = accepted)
}

/** Hit-tests the separate side-label hit column at [localY]. */
internal fun hitTestContextAxisSideLabel(
    layout: ContextAxisSideLabelLayout,
    localY: Double,
): ContextAxisSideLabel? {
    if (!localY.isFinite() || localY < 0.0 || localY > layout.axisHeight) return null
    for (label in layout.labels) {
        if (localY >= label.labelTop && localY <= label.labelBottom) {
            return label
        }
    }
    return null
}

/**
 * Pure bounded step navigation inside a hover group or hit-zone [bounds] (`pre-cost.md` L95).
 * Returns the next entry index strictly inside [bounds], or `null` when stepping past an edge.
 */
internal fun stepBoundedContextAxisEntry(
    bounds: ContextAxisHoverBounds,
    currentEntryIndex: Int,
    forward: Boolean,
): Int? {
    val next = if (forward) currentEntryIndex + 1 else currentEntryIndex - 1
    return if (next in bounds) next else null
}

private data class SideLabelCandidate(
    val priorityTier: Int,
    val sortMass: Long,
    val originalOrder: Int,
    val target: ContextAxisSideLabelTarget,
    val bounds: ContextAxisHoverBounds,
    val anchorY: Double,
    val measuredTokens: Long,
    val shareOfAxis: Double?,
    val itemCount: Int,
    val unmeasuredCount: Int,
    val isPinned: Boolean,
)

private fun findNonOverlappingTop(
    desiredTop: Double,
    rowHeight: Double,
    axisHeight: Double,
    occupied: List<Pair<Double, Double>>,
    allowDisplacement: Boolean,
): Double? {
    val maxTop = (axisHeight - rowHeight).coerceAtLeast(0.0)
    fun overlaps(top: Double): Boolean {
        val bottom = top + rowHeight
        for ((occTop, occBottom) in occupied) {
            if (top < occBottom - 1e-6 && bottom > occTop + 1e-6) return true
        }
        return false
    }

    val clamped = desiredTop.coerceIn(0.0, maxTop)
    if (!overlaps(clamped)) return clamped
    if (!allowDisplacement) return null

    // Pinned labels (parent groups, largest item) search nearest free slot within [0, maxTop].
    val sorted = occupied.sortedBy { it.first }
    var bestTop: Double? = null
    var bestDist = Double.POSITIVE_INFINITY

    fun consider(candidateTop: Double) {
        val t = candidateTop.coerceIn(0.0, maxTop)
        if (!overlaps(t)) {
            val dist = kotlin.math.abs(t - clamped)
            if (dist < bestDist) {
                bestDist = dist
                bestTop = t
            }
        }
    }

    consider(0.0)
    consider(maxTop)
    for ((occTop, occBottom) in sorted) {
        consider(occTop - rowHeight)
        consider(occBottom)
    }
    return bestTop
}

private fun buildParentGroupSummaries(
    entries: List<ContextAxisEntry>,
    totalMeasuredTokens: Long,
): List<ContextAxisParentGroupSummary> {
    val result = ArrayList<ContextAxisParentGroupSummary>(2)
    var index = 0
    while (index < entries.size) {
        val group = entries[index].parentGroup
        if (group == null) {
            index += 1
            continue
        }
        val start = index
        var massSum = 0L
        var zeroMeasured = 0
        var restricted = 0
        var media = 0
        var unknown = 0
        while (index < entries.size && entries[index].parentGroup == group) {
            val w = entries[index].weight
            massSum = saturatingAdd(massSum, w.mass)
            when (w) {
                is ContextAxisEntryWeight.Measured -> if (w.estimatedTokens == 0L) zeroMeasured += 1
                ContextAxisEntryWeight.ZeroMarker -> Unit
                is ContextAxisEntryWeight.Restricted -> restricted += 1
                is ContextAxisEntryWeight.Media -> media += 1
                ContextAxisEntryWeight.Unknown -> unknown += 1
            }
            index += 1
        }
        val unmeasured = restricted + media + unknown
        result += ContextAxisParentGroupSummary(
            group = group,
            bounds = ContextAxisHoverBounds(start, index),
            massStart = entries[start].massStart,
            massEnd = entries[index - 1].massEnd,
            measuredTokens = massSum,
            itemCount = index - start,
            zeroMeasuredCount = zeroMeasured,
            unmeasuredCount = unmeasured,
            restrictedCount = restricted,
            mediaCount = media,
            unknownCount = unknown,
            shareOfAxis = if (totalMeasuredTokens > 0L) {
                massSum.toDouble() / totalMeasuredTokens.toDouble()
            } else {
                null
            },
        )
    }
    return result
}

private fun buildSubclassSummaries(
    entries: List<ContextAxisEntry>,
    totalMeasuredTokens: Long,
): List<ContextAxisSubclassSummary> {
    val result = ArrayList<ContextAxisSubclassSummary>()
    var index = 0
    while (index < entries.size) {
        val sub = entries[index].subclass
        if (sub == null) {
            index += 1
            continue
        }
        val start = index
        var massSum = 0L
        var zeroMeasured = 0
        var unmeasured = 0
        while (index < entries.size && entries[index].subclass == sub) {
            val w = entries[index].weight
            massSum = saturatingAdd(massSum, w.mass)
            if (w is ContextAxisEntryWeight.Measured && w.estimatedTokens == 0L) zeroMeasured += 1
            if (w.isUnmeasured) unmeasured += 1
            index += 1
        }
        result += ContextAxisSubclassSummary(
            subclass = sub,
            bounds = ContextAxisHoverBounds(start, index),
            massStart = entries[start].massStart,
            massEnd = entries[index - 1].massEnd,
            measuredTokens = massSum,
            itemCount = index - start,
            zeroMeasuredCount = zeroMeasured,
            unmeasuredCount = unmeasured,
            shareOfAxis = if (totalMeasuredTokens > 0L) {
                massSum.toDouble() / totalMeasuredTokens.toDouble()
            } else {
                null
            },
        )
    }
    return result
}

private fun buildDenseCluster(
    model: ContextAxisModel,
    startInclusive: Int,
    endExclusive: Int,
    top: Double,
    bottom: Double,
): ContextAxisColorBand.DenseCluster {
    val massByColor = LongArray(ContextAxisColorKey.entries.size)
    var totalMass = 0L
    var positiveCount = 0
    var zeroAreaCount = 0
    var unmeasuredCount = 0
    for (i in startInclusive until endExclusive) {
        val entry = model.entries[i]
        val mass = entry.weight.mass
        if (mass > 0L) {
            positiveCount += 1
            totalMass = saturatingAdd(totalMass, mass)
            val ord = entry.colorKey.ordinal
            massByColor[ord] = saturatingAdd(massByColor[ord], mass)
        } else {
            zeroAreaCount += 1
            if (entry.weight.isUnmeasured) unmeasuredCount += 1
        }
    }
    val shares = ArrayList<ContextAxisSourceShare>()
    var dominantColor = model.entries[startInclusive].colorKey
    var dominantMass = -1L
    for (color in ContextAxisColorKey.entries) {
        val m = massByColor[color.ordinal]
        if (m > 0L) {
            if (m > dominantMass) {
                dominantMass = m
                dominantColor = color
            }
            shares += ContextAxisSourceShare(
                colorKey = color,
                measuredTokens = m,
                shareOfCluster = if (totalMass > 0L) m.toDouble() / totalMass.toDouble() else 0.0,
            )
        }
    }
    return ContextAxisColorBand.DenseCluster(
        bounds = ContextAxisHoverBounds(startInclusive, endExclusive),
        top = top,
        bottom = bottom,
        measuredTokens = totalMass,
        shareOfAxis = model.shareOfAxis(totalMass),
        positiveCount = positiveCount,
        zeroAreaCount = zeroAreaCount,
        unmeasuredCount = unmeasuredCount,
        dominantColorKey = dominantColor,
        isMixedColor = shares.size > 1,
        sourceShares = shares,
    )
}

private fun buildNotchCluster(
    entries: List<ContextAxisEntry>,
    startInclusive: Int,
    endExclusive: Int,
    anchorY: Double,
    axisHeight: Double,
    hitHalfSpan: Double,
): ContextAxisNotchCluster {
    var zeroMeasured = 0
    var zeroMarker = 0
    var restricted = 0
    var media = 0
    var unknown = 0
    for (i in startInclusive until endExclusive) {
        when (val w = entries[i].weight) {
            is ContextAxisEntryWeight.Measured -> if (w.estimatedTokens == 0L) zeroMeasured += 1
            ContextAxisEntryWeight.ZeroMarker -> zeroMarker += 1
            is ContextAxisEntryWeight.Restricted -> restricted += 1
            is ContextAxisEntryWeight.Media -> media += 1
            ContextAxisEntryWeight.Unknown -> unknown += 1
        }
    }
    val hitTop = (anchorY - hitHalfSpan).coerceIn(0.0, axisHeight)
    val hitBottom = (anchorY + hitHalfSpan).coerceIn(hitTop, axisHeight)
    return ContextAxisNotchCluster(
        anchorY = anchorY.coerceIn(0.0, axisHeight),
        hitTop = hitTop,
        hitBottom = hitBottom,
        bounds = ContextAxisHoverBounds(startInclusive, endExclusive),
        zeroMeasuredCount = zeroMeasured,
        zeroMarkerCount = zeroMarker,
        restrictedCount = restricted,
        mediaCount = media,
        unknownCount = unknown,
    )
}

private fun reuseParentGroupsForTotal(
    existing: List<ContextAxisParentGroupSummary>,
    previousTotalMeasured: Long,
    newTotalMeasured: Long,
): List<ContextAxisParentGroupSummary> {
    if (existing.isEmpty() || newTotalMeasured == previousTotalMeasured) return existing
    return existing.map { summary ->
        summary.copy(shareOfAxis = computeAxisShare(summary.measuredTokens, newTotalMeasured))
    }
}

private fun reuseSubclassesForTotal(
    existing: List<ContextAxisSubclassSummary>,
    previousTotalMeasured: Long,
    newTotalMeasured: Long,
): List<ContextAxisSubclassSummary> {
    if (existing.isEmpty() || newTotalMeasured == previousTotalMeasured) return existing
    return existing.map { summary ->
        summary.copy(shareOfAxis = computeAxisShare(summary.measuredTokens, newTotalMeasured))
    }
}

private fun computeAxisShare(measuredTokens: Long, totalMeasuredTokens: Long): Double? =
    if (totalMeasuredTokens <= 0L) null else measuredTokens.toDouble() / totalMeasuredTokens.toDouble()

private fun compareMassToPosition(mass: Long, position: AxisMassPosition): Int {
    mass.compareTo(position.whole).let { if (it != 0) return it }
    return if (position.fraction == 0.0) 0 else -1
}

private fun saturatingAdd(left: Long, right: Long): Long =
    if (left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right
