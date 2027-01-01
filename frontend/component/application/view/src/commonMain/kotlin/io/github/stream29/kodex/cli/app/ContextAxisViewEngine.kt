package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.contract.ContextAxisItem
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextSavedPrefix
import kotlin.math.abs
import kotlin.math.floor

private class ContextAxisViewSnapshotImpl(
    val model: ContextAxisModel,
    override val clientVersion: String?,
) : ContextAxisViewSnapshot {
    override val meterId: String get() = model.meterId
    override val runner: ContextRunnerKind get() = model.runner
    override val cut: ContextCompactionCut? get() = model.cut
    override val entryCount: Int get() = model.entries.size
    override val prefixEntryCount: Int get() = model.prefixEntryCount
    override val historyEntryCount: Int get() = model.historyEntryCount
    override val prefixMeasuredTokens: Long get() = model.prefixMeasuredTokens
    override val historyMeasuredTokens: Long get() = model.historyMeasuredTokens
    override val totalMeasuredTokens: Long get() = model.totalMeasuredTokens
    override val zeroMeasuredCount: Int get() = model.zeroMeasuredCount
    override val zeroMarkerCount: Int get() = model.zeroMarkerCount
    override val restrictedCount: Int get() = model.restrictedCount
    override val mediaCount: Int get() = model.mediaCount
    override val unknownCount: Int get() = model.unknownCount
    override val largestEntryIndex: Int? get() = model.largestEntryIndex
    override val largestHistoryEntryIndex: Int? get() = model.largestHistoryEntryIndex

    /** Lazy index-derived list view; never eagerly maps `model.entries` (§3.1). */
    override val entries: List<ContextAxisEntryView> = object : AbstractList<ContextAxisEntryView>() {
        override val size: Int
            get() = model.entries.size

        override fun get(index: Int): ContextAxisEntryView = entryAt(index)
    }

    override val parentGroups: List<ContextAxisParentGroupView> by lazy(LazyThreadSafetyMode.NONE) {
        model.parentGroups.map { it.toPublicView(model.totalMeasuredTokens) }
    }

    override val subclasses: List<ContextAxisSubclassView> by lazy(LazyThreadSafetyMode.NONE) {
        model.subclasses.map { it.toPublicView(model.totalMeasuredTokens) }
    }

    private data class BandProjectionCacheKey(
        val viewport: ContextAxisViewportState,
        val axisHeight: Double,
        val minStandaloneHeight: Double,
        val notchHitHalfSpan: Double,
    )

    private data class CachedBandProjection(
        val key: BandProjectionCacheKey,
        val internalLayout: ContextAxisBandLayout,
        val publicProjection: ContextAxisBandProjection,
    )

    private var cachedBandProjection: CachedBandProjection? = null

    override fun entryAt(index: Int): ContextAxisEntryView {
        val entry = model.entries[index]
        val publicKey = entry.key.toPublicKey()
        return ContextAxisEntryView(
            index = entry.index,
            key = publicKey,
            parentGroup = entry.parentGroup?.toPublicParentGroup(),
            subclass = entry.subclass?.toPublicSubclass(),
            paletteKey = entry.colorKey.toPublicPaletteKey(),
            weight = entry.weight.toPublicWeight(),
            massStart = entry.massStart,
            massEnd = entry.massEnd,
            shareOfAxis = model.shareOfAxis(entry.weight.mass),
            displayLabel = model.displayLabelFor(entry),
            provenanceLabel = contextAxisProvenanceLabel(publicKey, clientVersion),
        )
    }

    override fun entryKeyAt(index: Int): ContextAxisTargetKey =
        model.entries[index].key.toPublicKey()

    override fun displayLabelAt(index: Int): String =
        model.displayLabelAt(index)

    override fun entryIndexOfKey(key: ContextAxisTargetKey): Int? {
        if (key is ContextAxisTargetKey.HistoryItem) {
            var low = model.prefixEntryCount
            var high = model.entries.size - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                val entryKey = model.entries[mid].key as? ContextAxisEntryKey.HistoryItem
                    ?: return linearSearchKey(key)
                val cmp = entryKey.key.compareTo(key.key)
                when {
                    cmp < 0 -> low = mid + 1
                    cmp > 0 -> high = mid - 1
                    else -> return if (entryKey.kind == key.kind) mid else null
                }
            }
            return null
        }
        val limit = model.prefixEntryCount.coerceAtMost(model.entries.size)
        for (i in 0 until limit) {
            if (model.entries[i].key.matchesPublicKey(key)) return i
        }
        return null
    }

    private fun linearSearchKey(key: ContextAxisTargetKey): Int? {
        for (i in model.entries.indices) {
            if (model.entries[i].key.matchesPublicKey(key)) return i
        }
        return null
    }

    fun projectBandsCached(
        viewport: ContextAxisViewportState,
        axisHeight: Double,
        minStandaloneHeight: Double,
        notchHitHalfSpan: Double,
    ): ContextAxisBandProjection {
        val key = BandProjectionCacheKey(
            viewport = viewport,
            axisHeight = axisHeight,
            minStandaloneHeight = minStandaloneHeight,
            notchHitHalfSpan = notchHitHalfSpan,
        )
        val cached = cachedBandProjection
        if (cached != null && cached.key == key) {
            return cached.publicProjection
        }
        val layout = projectContextAxisBands(
            model = model,
            viewport = viewport.toInternalViewport(),
            axisHeight = axisHeight,
            minStandaloneHeight = minStandaloneHeight,
            notchHitHalfSpan = notchHitHalfSpan,
        )
        val visibleStart = if (layout.visibleEntryRange.isEmpty()) 0 else layout.visibleEntryRange.first
        val visibleEnd = if (layout.visibleEntryRange.isEmpty()) 0 else layout.visibleEntryRange.last + 1
        val publicProjection = ContextAxisBandProjection(
            axisHeight = layout.axisHeight,
            visibleEntryStartInclusive = visibleStart,
            visibleEntryEndExclusive = visibleEnd,
            bands = layout.bands.map { band -> band.toPublicBand() },
            notches = layout.notches.map { notch -> notch.toPublicNotch(model.totalMeasuredTokens == 0L) },
        )
        cachedBandProjection = CachedBandProjection(
            key = key,
            internalLayout = layout,
            publicProjection = publicProjection,
        )
        return publicProjection
    }

    fun internalBandLayoutForSideLabels(bandProjection: ContextAxisBandProjection): ContextAxisBandLayout {
        val cached = cachedBandProjection
        if (cached != null && cached.publicProjection === bandProjection) {
            return cached.internalLayout
        }
        val visibleRange = if (bandProjection.isEmpty) {
            IntRange.EMPTY
        } else {
            bandProjection.visibleEntryStartInclusive until bandProjection.visibleEntryEndExclusive
        }
        // Only SingleItem bands are read by layoutContextAxisSideLabels; skip DenseCluster and colorShares (§3.1).
        val singleItemBands = buildList {
            for (band in bandProjection.bands) {
                if (band is ContextAxisBandView.SingleItem) {
                    add(
                        ContextAxisColorBand.SingleItem(
                            entryIndex = band.entryIndex,
                            colorKey = band.paletteKey.toInternalColorKey(),
                            top = band.top,
                            bottom = band.bottom,
                            measuredTokens = band.measuredTokens,
                            shareOfAxis = band.shareOfAxis,
                        ),
                    )
                }
            }
        }
        return ContextAxisBandLayout(
            axisHeight = bandProjection.axisHeight,
            visibleEntryRange = visibleRange,
            bands = singleItemBands,
            notches = emptyList(),
        )
    }
}

/**
 * Incrementally extends an existing [ContextAxisViewSnapshot] with trailing Direct history entries
 * when compatible, reusing persistent vectors, prefix groups, and stats without rebuilding (§3.1).
 */
internal fun ContextAxisViewSnapshot.appendDirectEntriesIfCompatible(
    historyItems: List<ContextAxisItem>,
): ContextAxisViewSnapshot? {
    val impl = this as? ContextAxisViewSnapshotImpl ?: return null
    if (!impl.model.canAppendDirectEntries(historyItems, impl.model.historyEntryCount)) return null
    if (historyItems.size == impl.model.historyEntryCount) return this
    val nextModel = impl.model.appendDirectEntries(historyItems, fromIndex = impl.model.historyEntryCount)
    return ContextAxisViewSnapshotImpl(
        model = nextModel,
        clientVersion = impl.clientVersion,
    )
}

/**
 * Remaps [oldViewport] across a same-graph prefix/source update (§3):
 * - Fit stays Fit.
 * - Zoomed anchors the first visible surviving non-source entry (or nearest survivor if none are
 *   visible), preserves `visibleSpan` and intra-segment offset by shifting `from` by exact integer
 *   `newMassStart - oldMassStart`, and clamps to `[0, newTotal - visibleSpan]`.
 * - Falls back to Fit only when `newTotal <= oldViewport.visibleSpan` or no survivor exists.
 */
internal fun remapViewportForSameGraphPrefixChange(
    oldSnapshot: ContextAxisViewSnapshot,
    oldViewport: ContextAxisViewportState,
    newSnapshot: ContextAxisViewSnapshot,
): ContextAxisViewportState {
    val newTotal = newSnapshot.totalMeasuredTokens
    if (oldViewport.isFit || newTotal <= 1L) {
        return ContextAxisViewportState.fit(newTotal)
    }
    val oldSpan = oldViewport.visibleSpan
    if (!oldSpan.isFinite() || oldSpan <= 0.0 || newTotal.toDouble() <= oldSpan) {
        return ContextAxisViewportState.fit(newTotal)
    }
    val oldImpl = oldSnapshot as? ContextAxisViewSnapshotImpl ?: return ContextAxisViewportState.fit(newTotal)
    val newImpl = newSnapshot as? ContextAxisViewSnapshotImpl ?: return ContextAxisViewportState.fit(newTotal)

    val visibleRange = oldImpl.model.intersectingEntryRange(oldViewport.toInternalViewport())
    var anchorOldEntry: ContextAxisEntry? = null
    var anchorNewEntry: ContextAxisEntry? = null

    fun tryMatch(oldIndex: Int): Boolean {
        if (oldIndex !in oldImpl.model.entries.indices) return false
        val oldEntry = oldImpl.model.entries[oldIndex]
        if (oldEntry.key is ContextAxisEntryKey.CurrentSource) return false
        val newIndex = newImpl.entryIndexOfKey(oldEntry.key.toPublicKey()) ?: return false
        anchorOldEntry = oldEntry
        anchorNewEntry = newImpl.model.entries[newIndex]
        return true
    }

    if (!visibleRange.isEmpty()) {
        for (i in visibleRange) {
            if (tryMatch(i)) break
        }
        if (anchorOldEntry == null) {
            val maxDist = maxOf(
                visibleRange.first,
                (oldImpl.model.entries.size - 1) - visibleRange.last,
            )
            for (d in 1..maxDist) {
                if (tryMatch(visibleRange.last + d) || tryMatch(visibleRange.first - d)) break
            }
        }
    } else {
        for (i in oldImpl.model.entries.indices) {
            if (tryMatch(i)) break
        }
    }

    val matchedOld = anchorOldEntry ?: return ContextAxisViewportState.fit(newTotal)
    val matchedNew = anchorNewEntry ?: return ContextAxisViewportState.fit(newTotal)

    val clampedSpan = oldSpan.coerceIn(1.0, newTotal.toDouble())
    val newZoom = (newTotal.toDouble() / clampedSpan).coerceIn(1.0, newTotal.toDouble())
    if (newZoom <= 1.0) {
        return ContextAxisViewportState.fit(newTotal)
    }

    val deltaMass = matchedNew.massStart - matchedOld.massStart
    val shiftedFrom = shiftMassOffsetClamped(
        current = oldViewport.from,
        deltaWhole = deltaMass,
        totalMass = newTotal,
        visibleSpan = clampedSpan,
    )
    return ContextAxisViewportState(
        totalMass = newTotal,
        zoom = newZoom,
        from = shiftedFrom,
        visibleSpan = clampedSpan,
    )
}

public actual fun buildContextAxisViewSnapshot(
    savedPrefix: ContextSavedPrefix,
    cut: ContextCompactionCut?,
    historyItems: List<ContextAxisItem>,
    meterId: String,
    templates: ContextAxisTemplateWeights?,
    currentSources: ContextAxisWorkspaceSources?,
): ContextAxisViewSnapshot {
    val internalTemplates = templates?.let {
        ContextLocalTemplateWeights(
            cliEstimatedTokens = it.cliEstimatedTokens,
            runtimeEstimatedTokens = it.runtimeEstimatedTokens,
        )
    }
    val internalSources = currentSources?.let { sources ->
        ContextCurrentSourcesInput(
            settingsPosition = sources.settingsPosition,
            runner = sources.runner,
            meterId = sources.meterId,
            items = sources.items.map { item ->
                ContextCurrentSourceEntry(
                    index = item.index,
                    category = item.kind.toInternalCategory(),
                    measure = when (val m = item.measure) {
                        is ContextAxisWorkspaceSourceMeasure.Measured ->
                            ContextCurrentSourceMeasure.Measured(m.estimatedTokens)
                        is ContextAxisWorkspaceSourceMeasure.Restricted ->
                            ContextCurrentSourceMeasure.Restricted(m.reason)
                    },
                )
            },
        )
    }

    val model = buildContextAxisModel(
        savedPrefix = savedPrefix,
        cut = cut,
        historyItems = historyItems,
        meterId = meterId,
        templates = internalTemplates,
        currentSources = internalSources,
    )
    return ContextAxisViewSnapshotImpl(
        model = model,
        clientVersion = templates?.clientVersion,
    )
}

public actual fun ContextAxisViewSnapshot.projectAxisBands(
    viewport: ContextAxisViewportState,
    axisHeight: Double,
    minStandaloneHeight: Double,
    notchHitHalfSpan: Double,
): ContextAxisBandProjection =
    requireSnapshotImpl(this).projectBandsCached(
        viewport = viewport,
        axisHeight = axisHeight,
        minStandaloneHeight = minStandaloneHeight,
        notchHitHalfSpan = notchHitHalfSpan,
    )

public actual fun hitTestContextAxisProjection(
    projection: ContextAxisBandProjection,
    localY: Double,
): ContextAxisTrackHit? {
    if (!localY.isFinite() || localY < 0.0 || localY > projection.axisHeight) return null
    for (band in projection.bands) {
        if (band is ContextAxisBandView.SingleItem && localY >= band.top && localY <= band.bottom) {
            return ContextAxisTrackHit.Band(band)
        }
    }
    for (band in projection.bands) {
        if (band is ContextAxisBandView.DenseCluster && localY >= band.top && localY <= band.bottom) {
            return ContextAxisTrackHit.Band(band)
        }
    }
    var bestNotch: ContextAxisNotchView? = null
    var bestDistance = Double.POSITIVE_INFINITY
    for (notch in projection.notches) {
        if (localY >= notch.hitTop && localY <= notch.hitBottom) {
            val dist = abs(localY - notch.anchorY)
            if (dist < bestDistance) {
                bestDistance = dist
                bestNotch = notch
            }
        }
    }
    return bestNotch?.let { ContextAxisTrackHit.Notch(it) }
}

public actual fun ContextAxisViewSnapshot.layoutAxisSideLabels(
    viewport: ContextAxisViewportState,
    bandProjection: ContextAxisBandProjection,
    labelRowHeight: Double,
    activeHoveredEntryIndex: Int?,
    preferSubclassesWhenZoomed: Boolean,
): ContextAxisSideLabelProjection {
    val impl = requireSnapshotImpl(this)
    val internalViewport = viewport.toInternalViewport()
    val internalBandLayout = impl.internalBandLayoutForSideLabels(bandProjection)
    val internalLayout = layoutContextAxisSideLabels(
        model = impl.model,
        viewport = internalViewport,
        bandLayout = internalBandLayout,
        labelRowHeight = labelRowHeight,
        activeHoveredEntryIndex = activeHoveredEntryIndex,
        preferSubclassesWhenZoomed = preferSubclassesWhenZoomed,
    )
    val totalMeasured = impl.model.totalMeasuredTokens
    val publicLabels = internalLayout.labels.map { label ->
        val publicKind = when (val t = label.target) {
            is ContextAxisSideLabelTarget.ParentGroup ->
                ContextAxisSideLabelKind.ParentGroup(t.summary.toPublicView(totalMeasured))
            is ContextAxisSideLabelTarget.Subclass ->
                ContextAxisSideLabelKind.Subclass(t.summary.toPublicView(totalMeasured))
            is ContextAxisSideLabelTarget.SingleItem ->
                ContextAxisSideLabelKind.SingleItem(t.entryIndex)
        }
        val title: String
        val parentShortLabel: String?
        val itemCountBadge: String?
        val isEmphasized: Boolean
        val isIndented: Boolean
        val zeroMeasuredCount: Int
        val isPureMarker: Boolean

        when (publicKind) {
            is ContextAxisSideLabelKind.ParentGroup -> {
                title = publicKind.summary.label
                parentShortLabel = null
                itemCountBadge = "(${publicKind.summary.itemCount})"
                isEmphasized = true
                isIndented = false
                zeroMeasuredCount = publicKind.summary.zeroMeasuredCount
                isPureMarker = publicKind.summary.measuredTokens == 0L &&
                    publicKind.summary.zeroMeasuredCount == 0 &&
                    publicKind.summary.unmeasuredCount == 0
            }
            is ContextAxisSideLabelKind.Subclass -> {
                title = publicKind.summary.label
                parentShortLabel = contextAxisParentGroupShortLabel(publicKind.summary.parentGroup)
                itemCountBadge = if (publicKind.summary.itemCount > 1) "(${publicKind.summary.itemCount})" else null
                isEmphasized = false
                isIndented = true
                zeroMeasuredCount = publicKind.summary.zeroMeasuredCount
                isPureMarker = publicKind.summary.measuredTokens == 0L &&
                    publicKind.summary.zeroMeasuredCount == 0 &&
                    publicKind.summary.unmeasuredCount == 0
            }
            is ContextAxisSideLabelKind.SingleItem -> {
                val rawEntry = impl.model.entries[publicKind.entryIndex]
                title = impl.model.displayLabelFor(rawEntry)
                parentShortLabel = null
                itemCountBadge = null
                isEmphasized = false
                isIndented = false
                zeroMeasuredCount = if (rawEntry.weight is ContextAxisEntryWeight.Measured &&
                    rawEntry.weight.estimatedTokens == 0L
                ) {
                    1
                } else {
                    0
                }
                isPureMarker = rawEntry.weight is ContextAxisEntryWeight.ZeroMarker
            }
        }

        val share = impl.model.shareOfAxis(label.measuredTokens)
        val formatted = resolveSideLabelMetricColumns(
            measuredTokens = label.measuredTokens,
            shareOfAxis = share,
            zeroMeasuredCount = zeroMeasuredCount,
            unmeasuredCount = label.unmeasuredCount,
            isPureMarker = isPureMarker,
            hasTotalMeasured = impl.hasMeasuredTokens,
        )
        val hierarchyTitle = if (parentShortLabel != null) "$parentShortLabel / $title" else title
        val accessibility = buildString {
            append(hierarchyTitle)
            if (label.itemCount > 1) {
                append(", ")
                append(formatContextItemCount(label.itemCount))
            }
            when (formatted.metricKind) {
                ContextAxisMetricDisplayKind.Measured -> {
                    append(", ")
                    append(formatted.tokenText)
                    append(" estimated tokens")
                    formatted.shareText?.let { pct ->
                        append(", ")
                        append(pct)
                    }
                }
                ContextAxisMetricDisplayKind.GenuineZero -> {
                    append(", 0 estimated tokens")
                    formatted.shareText?.let { pct ->
                        append(", ")
                        append(pct)
                    }
                }
                ContextAxisMetricDisplayKind.PartialMeasured -> {
                    append(", ")
                    append(formatted.tokenText)
                    append(" known estimated tokens, ")
                    append(label.unmeasuredCount)
                    append(" unmeasured")
                    formatted.shareText?.let { pct ->
                        append(", ")
                        append(pct)
                    }
                }
                ContextAxisMetricDisplayKind.ZeroMarker -> append(", marker not measured")
                ContextAxisMetricDisplayKind.Unmeasured -> append(", unmeasured")
            }
        }
        ContextAxisSideLabelView(
            kind = publicKind,
            title = title,
            parentShortLabel = parentShortLabel,
            itemCountBadge = itemCountBadge,
            isEmphasized = isEmphasized,
            isIndented = isIndented,
            metricKind = formatted.metricKind,
            tokenText = formatted.tokenText,
            compactTokenText = formatted.compactTokenText,
            shareText = formatted.shareText,
            metricNote = formatted.metricNote,
            metricsLabel = formatted.metricsLabel,
            accessibilityLabel = accessibility,
            range = label.bounds.toPublicRange(),
            anchorY = label.anchorY,
            labelTop = label.labelTop,
            labelBottom = label.labelBottom,
            measuredTokens = label.measuredTokens,
            shareOfAxis = share,
            itemCount = label.itemCount,
            unmeasuredCount = label.unmeasuredCount,
            isPinned = label.isPinned,
        )
    }
    return ContextAxisSideLabelProjection(
        axisHeight = internalLayout.axisHeight,
        labels = publicLabels,
    )
}

public actual fun hitTestContextAxisSideLabels(
    projection: ContextAxisSideLabelProjection,
    localY: Double,
): ContextAxisSideLabelView? {
    if (!localY.isFinite() || localY < 0.0 || localY > projection.axisHeight) return null
    for (label in projection.labels) {
        if (localY >= label.labelTop && localY <= label.labelBottom) {
            return label
        }
    }
    return null
}

public actual fun formatContextAxisSideLabelForWidth(
    label: ContextAxisSideLabelView,
    availableColumns: Int,
): ContextAxisFormattedSideLabelColumns {
    val maxCols = availableColumns.coerceAtLeast(1)
    val indent = if (label.isIndented) "  " else ""
    val hierarchyPrefix = if (label.parentShortLabel != null) "$indent${label.parentShortLabel} / " else indent
    val countSuffix = label.itemCountBadge?.let { " $it" } ?: ""
    val fullPrimary = "$hierarchyPrefix${label.title}$countSuffix"
    val primaryWithoutCount = "$hierarchyPrefix${label.title}"
    val share = label.shareText

    fun totalWidth(primary: String, token: String?, pct: String?): Int {
        var width = primary.length
        if (token != null) width += 2 + token.length
        if (pct != null) width += 2 + pct.length
        return width
    }

    // Partial-measurement rows MUST always retain an explicit partial-measurement note alongside
    // their known figure (never rendering a partial sum as if it were a complete count; §6, #12).
    if (label.metricKind == ContextAxisMetricDisplayKind.PartialMeasured) {
        val knownFull = label.tokenText ?: "0"
        val knownCompact = label.compactTokenText ?: knownFull
        val partialFull = "$knownFull (+${label.unmeasuredCount} unmeasured)"
        val partialCompact = "$knownCompact (+${label.unmeasuredCount} unmeasured)"
        val partialShort = "$knownCompact +unmeasured"

        // 1. Full known figure + partial note + share + count.
        if (totalWidth(fullPrimary, partialFull, share) <= maxCols) {
            return ContextAxisFormattedSideLabelColumns(fullPrimary, partialFull, share)
        }
        // 2. Compact known figure + partial note + share + count (§6).
        if (totalWidth(fullPrimary, partialCompact, share) <= maxCols) {
            return ContextAxisFormattedSideLabelColumns(fullPrimary, partialCompact, share)
        }
        // 3. Omit share column (§6).
        if (totalWidth(fullPrimary, partialCompact, null) <= maxCols) {
            return ContextAxisFormattedSideLabelColumns(fullPrimary, partialCompact, null)
        }
        // 4. Omit item count suffix (§6).
        if (totalWidth(primaryWithoutCount, partialCompact, null) <= maxCols) {
            return ContextAxisFormattedSideLabelColumns(primaryWithoutCount, partialCompact, null)
        }
        // 5. Compact partial note before truncating base name.
        if (totalWidth(primaryWithoutCount, partialShort, null) <= maxCols) {
            return ContextAxisFormattedSideLabelColumns(primaryWithoutCount, partialShort, null)
        }
        // 6. Truncate base name preserving hierarchy prefix and `#N` ordinal while keeping partial note.
        val chosenPartial = when {
            maxCols >= partialCompact.length + 6 -> partialCompact
            maxCols >= partialShort.length + 6 -> partialShort
            else -> null
        }
        val tokenReserve = chosenPartial?.let { it.length + 2 } ?: 0
        val primaryBudget = (maxCols - tokenReserve).coerceAtLeast(1)
        val truncatedPrimary = truncatePreservingHierarchyAndOrdinal(
            hierarchyPrefix = hierarchyPrefix,
            title = label.title,
            maxLength = primaryBudget,
        )
        return ContextAxisFormattedSideLabelColumns(
            primaryText = truncatedPrimary,
            tokenText = chosenPartial,
            shareText = null,
        )
    }

    val fullToken = label.tokenText ?: label.metricNote
    val compactToken = label.compactTokenText ?: label.metricNote

    // 1. Full exact numbers + percentage + count.
    if (totalWidth(fullPrimary, fullToken, share) <= maxCols) {
        return ContextAxisFormattedSideLabelColumns(fullPrimary, fullToken, share)
    }
    // 2. Compact token numbers first (§6).
    if (totalWidth(fullPrimary, compactToken, share) <= maxCols) {
        return ContextAxisFormattedSideLabelColumns(fullPrimary, compactToken, share)
    }
    // 3. Omit percentage column (§6).
    if (totalWidth(fullPrimary, compactToken, null) <= maxCols) {
        return ContextAxisFormattedSideLabelColumns(fullPrimary, compactToken, null)
    }
    // 4. Omit item count suffix (§6).
    if (totalWidth(primaryWithoutCount, compactToken, null) <= maxCols) {
        return ContextAxisFormattedSideLabelColumns(primaryWithoutCount, compactToken, null)
    }
    // 5. Truncate base name while preserving hierarchy prefix and trailing `#N` ordinal (§6).
    val tokenReserve = if (compactToken != null && maxCols >= compactToken.length + 6) compactToken.length + 2 else 0
    val primaryBudget = (maxCols - tokenReserve).coerceAtLeast(1)
    val truncatedPrimary = truncatePreservingHierarchyAndOrdinal(
        hierarchyPrefix = hierarchyPrefix,
        title = label.title,
        maxLength = primaryBudget,
    )
    return ContextAxisFormattedSideLabelColumns(
        primaryText = truncatedPrimary,
        tokenText = if (tokenReserve > 0) compactToken else null,
        shareText = null,
    )
}

public actual fun stepContextAxisEntryInRange(
    range: ContextAxisEntryRange,
    currentEntryIndex: Int,
    forward: Boolean,
): Int? = stepBoundedContextAxisEntry(
    bounds = ContextAxisHoverBounds(range.startInclusive, range.endExclusive),
    currentEntryIndex = currentEntryIndex,
    forward = forward,
)

public actual fun zoomContextAxisViewportAtAnchor(
    viewport: ContextAxisViewportState,
    zoomFactor: Double,
    anchorRatio: Double,
    consumeAtLimit: Boolean,
): ContextAxisViewportStep = zoomContextAxisAtAnchor(
    viewport = viewport.toInternalViewport(),
    zoomFactor = zoomFactor,
    anchorRatio = anchorRatio,
    consumeAtLimit = consumeAtLimit,
).toPublicStep()

public actual fun zoomContextAxisViewportByButton(
    viewport: ContextAxisViewportState,
    zoomIn: Boolean,
): ContextAxisViewportStep = zoomContextAxisByButton(
    viewport = viewport.toInternalViewport(),
    zoomIn = zoomIn,
).toPublicStep()

public actual fun panContextAxisViewportByFraction(
    viewport: ContextAxisViewportState,
    deltaFractionOfView: Double,
): ContextAxisViewportStep = panContextAxisByFraction(
    viewport = viewport.toInternalViewport(),
    deltaFractionOfView = deltaFractionOfView,
).toPublicStep()

public actual fun applyContextAxisViewportDragPan(
    viewport: ContextAxisViewportState,
    pointerDeltaY: Double,
    axisHeight: Double,
): ContextAxisViewportStep = applyContextAxisDragPan(
    viewport = viewport.toInternalViewport(),
    pointerDeltaY = pointerDeltaY,
    axisHeight = axisHeight,
).toPublicStep()

public actual fun applyContextAxisViewportWebWheel(
    viewport: ContextAxisViewportState,
    deltaY: Double,
    deltaMode: ContextAxisWheelMode,
    localYPx: Double,
    layoutHeightPx: Double,
    density: Double,
    ctrlPressed: Boolean,
    hasOtherModifiers: Boolean,
    isDragging: Boolean,
): ContextAxisViewportStep = applyContextAxisWebWheel(
    viewport = viewport.toInternalViewport(),
    deltaY = deltaY,
    deltaMode = when (deltaMode) {
        ContextAxisWheelMode.Pixel -> ContextAxisWheelDeltaMode.Pixel
        ContextAxisWheelMode.Line -> ContextAxisWheelDeltaMode.Line
        ContextAxisWheelMode.Page -> ContextAxisWheelDeltaMode.Page
    },
    localYPx = localYPx,
    layoutHeightPx = layoutHeightPx,
    density = density,
    ctrlPressed = ctrlPressed,
    hasOtherModifiers = hasOtherModifiers,
    isDragging = isDragging,
).toPublicStep()

public actual fun applyContextAxisViewportTuiWheel(
    viewport: ContextAxisViewportState,
    wheelUp: Boolean,
    localRow: Int,
    axisHeightRows: Int,
    ctrlPressed: Boolean,
    hasOtherModifiers: Boolean,
    isDragging: Boolean,
): ContextAxisViewportStep = applyContextAxisTuiWheel(
    viewport = viewport.toInternalViewport(),
    wheelUp = wheelUp,
    localRow = localRow,
    axisHeightRows = axisHeightRows,
    ctrlPressed = ctrlPressed,
    hasOtherModifiers = hasOtherModifiers,
    isDragging = isDragging,
).toPublicStep()

public actual fun resolveContextAxisKeyCommand(
    character: Char?,
    isEqualsKey: Boolean,
    isPlusKey: Boolean,
    isMinusKey: Boolean,
    isZeroKey: Boolean,
    isArrowUp: Boolean,
    isArrowDown: Boolean,
    isPageUp: Boolean,
    isPageDown: Boolean,
    ctrlPressed: Boolean,
    metaPressed: Boolean,
    altPressed: Boolean,
    shiftPressed: Boolean,
    isImeComposing: Boolean,
): ContextAxisKeyCommand? {
    if (isImeComposing || ctrlPressed || metaPressed || altPressed) return null

    // Handle `+` (including Shift+=), `-`, and `0` BEFORE the Shift / Fit pan filter (§4).
    if (isPlusKey || character == '+' || (isEqualsKey && shiftPressed)) {
        return ContextAxisKeyCommand.ZoomIn
    }
    if (isMinusKey || character == '-') {
        return ContextAxisKeyCommand.ZoomOut
    }
    if (!shiftPressed && (isZeroKey || character == '0')) {
        return ContextAxisKeyCommand.ResetFit
    }

    if (shiftPressed) return null
    return when {
        isArrowUp -> ContextAxisKeyCommand.PanUp
        isArrowDown -> ContextAxisKeyCommand.PanDown
        isPageUp -> ContextAxisKeyCommand.PageUp
        isPageDown -> ContextAxisKeyCommand.PageDown
        else -> null
    }
}

public actual fun applyContextAxisKeyCommand(
    viewport: ContextAxisViewportState,
    command: ContextAxisKeyCommand,
    lineStepFraction: Double,
    pageStepFraction: Double,
): ContextAxisViewportStep = when (command) {
    ContextAxisKeyCommand.ZoomIn -> zoomContextAxisViewportByButton(viewport, zoomIn = true)
    ContextAxisKeyCommand.ZoomOut -> zoomContextAxisViewportByButton(viewport, zoomIn = false)
    ContextAxisKeyCommand.ResetFit -> {
        val fit = ContextAxisViewportState.fit(viewport.totalMass)
        ContextAxisViewportStep(
            viewport = fit,
            consumed = true,
            changed = fit != viewport,
        )
    }
    ContextAxisKeyCommand.PanUp -> panContextAxisViewportByFraction(viewport, -lineStepFraction)
    ContextAxisKeyCommand.PanDown -> panContextAxisViewportByFraction(viewport, lineStepFraction)
    ContextAxisKeyCommand.PageUp -> panContextAxisViewportByFraction(viewport, -pageStepFraction)
    ContextAxisKeyCommand.PageDown -> panContextAxisViewportByFraction(viewport, pageStepFraction)
}

private data class SideLabelMetricColumns(
    val metricKind: ContextAxisMetricDisplayKind,
    val tokenText: String?,
    val compactTokenText: String?,
    val shareText: String?,
    val metricNote: String?,
    val metricsLabel: String,
)

private fun resolveSideLabelMetricColumns(
    measuredTokens: Long,
    shareOfAxis: Double?,
    zeroMeasuredCount: Int,
    unmeasuredCount: Int,
    isPureMarker: Boolean,
    hasTotalMeasured: Boolean,
): SideLabelMetricColumns {
    if (isPureMarker) {
        return SideLabelMetricColumns(
            metricKind = ContextAxisMetricDisplayKind.ZeroMarker,
            tokenText = null,
            compactTokenText = null,
            shareText = null,
            metricNote = "marker",
            metricsLabel = "marker",
        )
    }
    val hasMeasuredItems = measuredTokens > 0L || zeroMeasuredCount > 0
    if (hasMeasuredItems) {
        val full = formatContextInteger(measuredTokens)
        val compact = formatContextCompactInteger(measuredTokens)
        val pct = if (hasTotalMeasured) {
            if (measuredTokens == 0L) "0%" else formatContextSharePercent(shareOfAxis)
        } else {
            null
        }
        if (unmeasuredCount > 0) {
            val note = "known + $unmeasuredCount unmeasured"
            val summary = buildString {
                append(full)
                if (pct != null) append("  ").append(pct)
                append("  (").append(note).append(')')
            }
            return SideLabelMetricColumns(
                metricKind = ContextAxisMetricDisplayKind.PartialMeasured,
                tokenText = full,
                compactTokenText = compact,
                shareText = pct,
                metricNote = note,
                metricsLabel = summary,
            )
        }
        val summary = if (pct != null) "$full  $pct" else full
        return SideLabelMetricColumns(
            metricKind = if (measuredTokens == 0L) {
                ContextAxisMetricDisplayKind.GenuineZero
            } else {
                ContextAxisMetricDisplayKind.Measured
            },
            tokenText = full,
            compactTokenText = compact,
            shareText = pct,
            metricNote = null,
            metricsLabel = summary,
        )
    }
    if (unmeasuredCount > 0) {
        return SideLabelMetricColumns(
            metricKind = ContextAxisMetricDisplayKind.Unmeasured,
            tokenText = null,
            compactTokenText = null,
            shareText = null,
            metricNote = "unmeasured",
            metricsLabel = "unmeasured",
        )
    }
    return SideLabelMetricColumns(
        metricKind = ContextAxisMetricDisplayKind.Unmeasured,
        tokenText = null,
        compactTokenText = null,
        shareText = null,
        metricNote = "unmeasured",
        metricsLabel = "unmeasured",
    )
}

private fun truncatePreservingHierarchyAndOrdinal(
    hierarchyPrefix: String,
    title: String,
    maxLength: Int,
): String {
    if (maxLength <= 0) return ""
    val full = hierarchyPrefix + title
    if (full.length <= maxLength) return full
    val hashIndex = title.lastIndexOf(" #")
    val hasOrdinal = hashIndex > 0 && hashIndex + 2 < title.length &&
        title.substring(hashIndex + 2).all { it.isDigit() }
    val baseName = if (hasOrdinal) title.substring(0, hashIndex) else title
    val ordinalSuffix = if (hasOrdinal) title.substring(hashIndex) else ""

    val fixedLength = hierarchyPrefix.length + ordinalSuffix.length
    if (fixedLength + 2 <= maxLength) {
        val baseBudget = (maxLength - fixedLength - 1).coerceAtLeast(1)
        val clippedBase = baseName.take(baseBudget).trimEnd()
        return "$hierarchyPrefix$clippedBase…$ordinalSuffix"
    }
    if (ordinalSuffix.isNotEmpty() && ordinalSuffix.length + 2 <= maxLength) {
        val leadingBudget = (maxLength - ordinalSuffix.length - 1).coerceAtLeast(1)
        return "${(hierarchyPrefix + baseName).take(leadingBudget).trimEnd()}…$ordinalSuffix"
    }
    return if (maxLength == 1) full.take(1) else "${full.take(maxLength - 1).trimEnd()}…"
}

private fun shiftMassOffsetClamped(
    current: ContextAxisMassOffset,
    deltaWhole: Long,
    totalMass: Long,
    visibleSpan: Double,
): ContextAxisMassOffset {
    if (totalMass <= 1L || !visibleSpan.isFinite()) return ContextAxisMassOffset.Zero
    val clampedSpan = visibleSpan.coerceIn(1.0, totalMass.toDouble())
    val spanFloor = floor(clampedSpan)
    val spanFrac = clampedSpan - spanFloor
    val spanWhole = spanFloor.toLong().coerceIn(0L, totalMass)
    val maxStart = if (spanFrac == 0.0) {
        ContextAxisMassOffset((totalMass - spanWhole).coerceAtLeast(0L), 0.0)
    } else {
        val whole = totalMass - spanWhole - 1L
        if (whole < 0L) ContextAxisMassOffset.Zero else ContextAxisMassOffset(whole, (1.0 - spanFrac).coerceIn(0.0, 1.0))
    }
    val nextWhole = when {
        deltaWhole > 0L && current.whole > Long.MAX_VALUE - deltaWhole -> Long.MAX_VALUE
        deltaWhole < 0L && current.whole < Long.MIN_VALUE - deltaWhole -> Long.MIN_VALUE
        else -> current.whole + deltaWhole
    }
    if (nextWhole < 0L) return ContextAxisMassOffset.Zero
    val candidate = ContextAxisMassOffset(nextWhole, current.fraction)
    return if (candidate >= maxStart) maxStart else candidate
}

private fun requireSnapshotImpl(snapshot: ContextAxisViewSnapshot): ContextAxisViewSnapshotImpl =
    snapshot as? ContextAxisViewSnapshotImpl
        ?: throw IllegalArgumentException("Unsupported ContextAxisViewSnapshot implementation.")

private fun ContextAxisWorkspaceSourceKind.toInternalCategory(): ContextCurrentSourceCategory = when (this) {
    ContextAxisWorkspaceSourceKind.Skill -> ContextCurrentSourceCategory.Skill
    ContextAxisWorkspaceSourceKind.AgentsMd -> ContextCurrentSourceCategory.AgentsMd
}

private fun ContextCurrentSourceCategory.toPublicSourceKind(): ContextAxisWorkspaceSourceKind = when (this) {
    ContextCurrentSourceCategory.Skill -> ContextAxisWorkspaceSourceKind.Skill
    ContextCurrentSourceCategory.AgentsMd -> ContextAxisWorkspaceSourceKind.AgentsMd
}

private fun ContextLocalTemplateKind.toPublicTemplateKind(): ContextAxisTemplateKind = when (this) {
    ContextLocalTemplateKind.KodexCli -> ContextAxisTemplateKind.KodexCli
    ContextLocalTemplateKind.BuiltInRuntime -> ContextAxisTemplateKind.BuiltInRuntime
    ContextLocalTemplateKind.AcpRuntime -> ContextAxisTemplateKind.AcpRuntime
}

private fun ContextAxisParentGroup.toPublicParentGroup(): ContextAxisParentGroupKind = when (this) {
    ContextAxisParentGroup.ContextInjectionPrefix -> ContextAxisParentGroupKind.ContextInjectionPrefix
    ContextAxisParentGroup.CompactionPrefix -> ContextAxisParentGroupKind.CompactionPrefix
}

private fun ContextAxisSubclass.toPublicSubclass(): ContextAxisSubclassKind = when (this) {
    ContextAxisSubclass.SavedInstructions -> ContextAxisSubclassKind.SavedInstructions
    ContextAxisSubclass.KodexCli -> ContextAxisSubclassKind.KodexCli
    ContextAxisSubclass.Runtime -> ContextAxisSubclassKind.Runtime
    ContextAxisSubclass.AgentIdentity -> ContextAxisSubclassKind.AgentIdentity
    ContextAxisSubclass.Skills -> ContextAxisSubclassKind.Skills
    ContextAxisSubclass.AgentsMd -> ContextAxisSubclassKind.AgentsMd
    ContextAxisSubclass.WorkingDirectory -> ContextAxisSubclassKind.WorkingDirectory
    ContextAxisSubclass.RetainedHistory -> ContextAxisSubclassKind.RetainedHistory
    ContextAxisSubclass.Handoff -> ContextAxisSubclassKind.Handoff
    ContextAxisSubclass.Summary -> ContextAxisSubclassKind.Summary
    ContextAxisSubclass.NativeArtifact -> ContextAxisSubclassKind.NativeArtifact
}

private fun ContextAxisColorKey.toPublicPaletteKey(): ContextAxisPaletteKey = when (this) {
    ContextAxisColorKey.PrefixSaved -> ContextAxisPaletteKey.PrefixSaved
    ContextAxisColorKey.PrefixTemplate -> ContextAxisPaletteKey.PrefixTemplate
    ContextAxisColorKey.PrefixIdentity -> ContextAxisPaletteKey.PrefixIdentity
    ContextAxisColorKey.PrefixCurrentSource -> ContextAxisPaletteKey.PrefixCurrentSource
    ContextAxisColorKey.InputEvent -> ContextAxisPaletteKey.InputEvent
    ContextAxisColorKey.Model -> ContextAxisPaletteKey.Model
    ContextAxisColorKey.ToolCall -> ContextAxisPaletteKey.ToolCall
    ContextAxisColorKey.ToolResult -> ContextAxisPaletteKey.ToolResult
    ContextAxisColorKey.OtherTool -> ContextAxisPaletteKey.OtherTool
    ContextAxisColorKey.CheckpointArtifact -> ContextAxisPaletteKey.CheckpointArtifact
}

private fun ContextAxisPaletteKey.toInternalColorKey(): ContextAxisColorKey = when (this) {
    ContextAxisPaletteKey.PrefixSaved -> ContextAxisColorKey.PrefixSaved
    ContextAxisPaletteKey.PrefixTemplate -> ContextAxisColorKey.PrefixTemplate
    ContextAxisPaletteKey.PrefixIdentity -> ContextAxisColorKey.PrefixIdentity
    ContextAxisPaletteKey.PrefixCurrentSource -> ContextAxisColorKey.PrefixCurrentSource
    ContextAxisPaletteKey.InputEvent -> ContextAxisColorKey.InputEvent
    ContextAxisPaletteKey.Model -> ContextAxisColorKey.Model
    ContextAxisPaletteKey.ToolCall -> ContextAxisColorKey.ToolCall
    ContextAxisPaletteKey.ToolResult -> ContextAxisColorKey.ToolResult
    ContextAxisPaletteKey.OtherTool -> ContextAxisColorKey.OtherTool
    ContextAxisPaletteKey.CheckpointArtifact -> ContextAxisColorKey.CheckpointArtifact
}

private fun ContextAxisEntryKey.toPublicKey(): ContextAxisTargetKey = when (this) {
    is ContextAxisEntryKey.SavedSetting -> ContextAxisTargetKey.SavedSetting(position, field)
    is ContextAxisEntryKey.LocalTemplate -> ContextAxisTargetKey.LocalTemplate(template.toPublicTemplateKind())
    ContextAxisEntryKey.AgentIdentity -> ContextAxisTargetKey.AgentIdentity
    is ContextAxisEntryKey.CurrentSource -> ContextAxisTargetKey.CurrentSource(index, category.toPublicSourceKind())
    is ContextAxisEntryKey.HistoryItem -> ContextAxisTargetKey.HistoryItem(key, kind)
}

private fun ContextAxisEntryKey.matchesPublicKey(other: ContextAxisTargetKey): Boolean = when (this) {
    is ContextAxisEntryKey.SavedSetting ->
        other is ContextAxisTargetKey.SavedSetting && position == other.position && field == other.field
    is ContextAxisEntryKey.LocalTemplate ->
        other is ContextAxisTargetKey.LocalTemplate && template.toPublicTemplateKind() == other.template
    ContextAxisEntryKey.AgentIdentity ->
        other === ContextAxisTargetKey.AgentIdentity
    is ContextAxisEntryKey.CurrentSource ->
        other is ContextAxisTargetKey.CurrentSource && index == other.index && category.toPublicSourceKind() == other.kind
    is ContextAxisEntryKey.HistoryItem ->
        other is ContextAxisTargetKey.HistoryItem && key == other.key && kind == other.kind
}

private fun ContextAxisEntryWeight.toPublicWeight(): ContextAxisWeightView = when (this) {
    is ContextAxisEntryWeight.Measured -> ContextAxisWeightView.Measured(estimatedTokens)
    ContextAxisEntryWeight.ZeroMarker -> ContextAxisWeightView.ZeroMarker
    is ContextAxisEntryWeight.Restricted -> ContextAxisWeightView.Restricted(reason)
    is ContextAxisEntryWeight.Media -> ContextAxisWeightView.Media(category)
    ContextAxisEntryWeight.Unknown -> ContextAxisWeightView.Unknown
}

private fun ContextAxisHoverBounds.toPublicRange(): ContextAxisEntryRange =
    ContextAxisEntryRange(startInclusive, endExclusive)

private fun ContextAxisParentGroupSummary.toPublicView(totalMeasuredTokens: Long): ContextAxisParentGroupView {
    val publicKind = group.toPublicParentGroup()
    return ContextAxisParentGroupView(
        kind = publicKind,
        label = contextAxisParentGroupLabel(publicKind),
        range = bounds.toPublicRange(),
        massStart = massStart,
        massEnd = massEnd,
        measuredTokens = measuredTokens,
        itemCount = itemCount,
        zeroMeasuredCount = zeroMeasuredCount,
        unmeasuredCount = unmeasuredCount,
        restrictedCount = restrictedCount,
        mediaCount = mediaCount,
        unknownCount = unknownCount,
        shareOfAxis = if (totalMeasuredTokens > 0L) {
            measuredTokens.toDouble() / totalMeasuredTokens.toDouble()
        } else {
            null
        },
    )
}

private fun ContextAxisSubclassSummary.toPublicView(totalMeasuredTokens: Long): ContextAxisSubclassView {
    val publicKind = subclass.toPublicSubclass()
    return ContextAxisSubclassView(
        kind = publicKind,
        label = contextAxisSubclassLabel(publicKind),
        range = bounds.toPublicRange(),
        massStart = massStart,
        massEnd = massEnd,
        measuredTokens = measuredTokens,
        itemCount = itemCount,
        zeroMeasuredCount = zeroMeasuredCount,
        unmeasuredCount = unmeasuredCount,
        shareOfAxis = if (totalMeasuredTokens > 0L) {
            measuredTokens.toDouble() / totalMeasuredTokens.toDouble()
        } else {
            null
        },
    )
}

private fun ContextAxisColorBand.toPublicBand(): ContextAxisBandView = when (this) {
    is ContextAxisColorBand.SingleItem -> ContextAxisBandView.SingleItem(
        entryIndex = entryIndex,
        paletteKey = colorKey.toPublicPaletteKey(),
        top = top,
        bottom = bottom,
        measuredTokens = measuredTokens,
        shareOfAxis = shareOfAxis,
    )
    is ContextAxisColorBand.DenseCluster -> {
        val publicRange = bounds.toPublicRange()
        val firstOrdinal = publicRange.startInclusive + 1
        val lastOrdinal = publicRange.endExclusive
        ContextAxisBandView.DenseCluster(
            range = publicRange,
            top = top,
            bottom = bottom,
            measuredTokens = measuredTokens,
            shareOfAxis = shareOfAxis,
            positiveCount = positiveCount,
            zeroAreaCount = zeroAreaCount,
            unmeasuredCount = unmeasuredCount,
            dominantPaletteKey = dominantColorKey.toPublicPaletteKey(),
            isMixedColor = isMixedColor,
            colorShares = sourceShares.map { share ->
                ContextAxisClusterColorShare(
                    paletteKey = share.colorKey.toPublicPaletteKey(),
                    measuredTokens = share.measuredTokens,
                    shareOfCluster = share.shareOfCluster,
                )
            },
            rangeSummaryLabel = "Items $firstOrdinal-$lastOrdinal (${formatContextItemCount(publicRange.count)})",
        )
    }
}

private fun ContextAxisNotchCluster.toPublicNotch(axisHasZeroMeasuredTokens: Boolean): ContextAxisNotchView {
    val publicRange = bounds.toPublicRange()
    val summary = if (axisHasZeroMeasuredTokens) {
        "${ContextInspectionUiSpec.NoMeasuredTokensLabel} (${formatContextItemCount(publicRange.count)})"
    } else if (publicRange.count == 1) {
        "1 zero-area item"
    } else {
        "${formatContextItemCount(publicRange.count)} (zero area)"
    }
    return ContextAxisNotchView(
        anchorY = anchorY,
        hitTop = hitTop,
        hitBottom = hitBottom,
        range = publicRange,
        zeroMeasuredCount = zeroMeasuredCount,
        zeroMarkerCount = zeroMarkerCount,
        restrictedCount = restrictedCount,
        mediaCount = mediaCount,
        unknownCount = unknownCount,
        summaryLabel = summary,
    )
}

private fun ContextAxisViewportState.toInternalViewport(): ContextAxisViewport =
    ContextAxisViewport(
        totalMass = totalMass,
        zoom = zoom,
        from = AxisMassPosition(from.whole, from.fraction),
        visibleSpan = visibleSpan,
    )

private fun ContextAxisGestureResult.toPublicStep(): ContextAxisViewportStep =
    ContextAxisViewportStep(
        viewport = ContextAxisViewportState(
            totalMass = viewport.totalMass,
            zoom = viewport.zoom,
            from = ContextAxisMassOffset(viewport.from.whole, viewport.from.fraction),
            visibleSpan = viewport.visibleSpan,
        ),
        consumed = consumed,
        changed = changed,
    )
