package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.contract.ContextAxisItem
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextSavedPrefix
import io.github.stream29.kodex.agentstorage.contract.ContextSettingField

private class ContextAxisViewSnapshotImpl(
    val model: ContextAxisModel,
    override val clientVersion: String?,
    override val entries: List<ContextAxisEntryView>,
    override val parentGroups: List<ContextAxisParentGroupView>,
    override val subclasses: List<ContextAxisSubclassView>,
) : ContextAxisViewSnapshot {
    override val meterId: String get() = model.meterId
    override val runner: ContextRunnerKind get() = model.runner
    override val cut: ContextCompactionCut? get() = model.cut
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
    val version = templates?.clientVersion
    val entryViews = model.entries.map { entry ->
        val publicKey = entry.key.toPublicKey()
        val publicSubclass = entry.subclass?.toPublicSubclass()
        ContextAxisEntryView(
            index = entry.index,
            key = publicKey,
            parentGroup = entry.parentGroup?.toPublicParentGroup(),
            subclass = publicSubclass,
            paletteKey = entry.colorKey.toPublicPaletteKey(),
            weight = entry.weight.toPublicWeight(),
            massStart = entry.massStart,
            massEnd = entry.massEnd,
            shareOfAxis = model.shareOfAxis(entry.weight.mass),
            displayLabel = entryDisplayLabel(publicKey, publicSubclass),
            provenanceLabel = contextAxisProvenanceLabel(publicKey, version),
        )
    }
    val parentGroupViews = model.parentGroups.map { it.toPublicView() }
    val subclassViews = model.subclasses.map { it.toPublicView() }
    return ContextAxisViewSnapshotImpl(
        model = model,
        clientVersion = version,
        entries = entryViews,
        parentGroups = parentGroupViews,
        subclasses = subclassViews,
    )
}

public actual fun ContextAxisViewSnapshot.projectAxisBands(
    viewport: ContextAxisViewportState,
    axisHeight: Double,
    minStandaloneHeight: Double,
    notchHitHalfSpan: Double,
): ContextAxisBandProjection {
    val impl = requireSnapshotImpl(this)
    val layout = projectContextAxisBands(
        model = impl.model,
        viewport = viewport.toInternalViewport(),
        axisHeight = axisHeight,
        minStandaloneHeight = minStandaloneHeight,
        notchHitHalfSpan = notchHitHalfSpan,
    )
    val visibleStart = if (layout.visibleEntryRange.isEmpty()) 0 else layout.visibleEntryRange.first
    val visibleEnd = if (layout.visibleEntryRange.isEmpty()) 0 else layout.visibleEntryRange.last + 1
    return ContextAxisBandProjection(
        axisHeight = layout.axisHeight,
        visibleEntryStartInclusive = visibleStart,
        visibleEntryEndExclusive = visibleEnd,
        bands = layout.bands.map { band -> band.toPublicBand() },
        notches = layout.notches.map { notch -> notch.toPublicNotch(impl.model.totalMeasuredTokens == 0L) },
    )
}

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
            val dist = kotlin.math.abs(localY - notch.anchorY)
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
    val visibleRange = if (bandProjection.isEmpty) {
        IntRange.EMPTY
    } else {
        bandProjection.visibleEntryStartInclusive until bandProjection.visibleEntryEndExclusive
    }
    val internalBandLayout = ContextAxisBandLayout(
        axisHeight = bandProjection.axisHeight,
        visibleEntryRange = visibleRange,
        bands = bandProjection.bands.map { it.toInternalBand() },
        notches = emptyList(),
    )
    val internalLayout = layoutContextAxisSideLabels(
        model = impl.model,
        viewport = internalViewport,
        bandLayout = internalBandLayout,
        labelRowHeight = labelRowHeight,
        activeHoveredEntryIndex = activeHoveredEntryIndex,
        preferSubclassesWhenZoomed = preferSubclassesWhenZoomed,
    )
    val publicLabels = internalLayout.labels.map { label ->
        val publicKind = when (val t = label.target) {
            is ContextAxisSideLabelTarget.ParentGroup ->
                ContextAxisSideLabelKind.ParentGroup(t.summary.toPublicView())
            is ContextAxisSideLabelTarget.Subclass ->
                ContextAxisSideLabelKind.Subclass(t.summary.toPublicView())
            is ContextAxisSideLabelTarget.SingleItem ->
                ContextAxisSideLabelKind.SingleItem(t.entryIndex)
        }
        val title = when (publicKind) {
            is ContextAxisSideLabelKind.ParentGroup -> publicKind.summary.label
            is ContextAxisSideLabelKind.Subclass -> publicKind.summary.label
            is ContextAxisSideLabelKind.SingleItem -> impl.entries[publicKind.entryIndex].displayLabel
        }
        val metrics = formatSideLabelMetrics(
            measuredTokens = label.measuredTokens,
            shareOfAxis = label.shareOfAxis,
            itemCount = label.itemCount,
            unmeasuredCount = label.unmeasuredCount,
            hasTotalMeasured = impl.hasMeasuredTokens,
            axisHasUnmeasured = impl.unmeasuredCount > 0,
        )
        ContextAxisSideLabelView(
            kind = publicKind,
            title = title,
            metricsLabel = metrics,
            accessibilityLabel = "$title, $metrics",
            range = label.bounds.toPublicRange(),
            anchorY = label.anchorY,
            labelTop = label.labelTop,
            labelBottom = label.labelBottom,
            measuredTokens = label.measuredTokens,
            shareOfAxis = label.shareOfAxis,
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

private fun ContextAxisEntryWeight.toPublicWeight(): ContextAxisWeightView = when (this) {
    is ContextAxisEntryWeight.Measured -> ContextAxisWeightView.Measured(estimatedTokens)
    ContextAxisEntryWeight.ZeroMarker -> ContextAxisWeightView.ZeroMarker
    is ContextAxisEntryWeight.Restricted -> ContextAxisWeightView.Restricted(reason)
    is ContextAxisEntryWeight.Media -> ContextAxisWeightView.Media(category)
    ContextAxisEntryWeight.Unknown -> ContextAxisWeightView.Unknown
}

private fun ContextAxisHoverBounds.toPublicRange(): ContextAxisEntryRange =
    ContextAxisEntryRange(startInclusive, endExclusive)

private fun ContextAxisParentGroupSummary.toPublicView(): ContextAxisParentGroupView {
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
        shareOfAxis = shareOfAxis,
    )
}

private fun ContextAxisSubclassSummary.toPublicView(): ContextAxisSubclassView {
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
        shareOfAxis = shareOfAxis,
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

private fun ContextAxisBandView.toInternalBand(): ContextAxisColorBand = when (this) {
    is ContextAxisBandView.SingleItem -> ContextAxisColorBand.SingleItem(
        entryIndex = entryIndex,
        colorKey = paletteKey.toInternalColorKey(),
        top = top,
        bottom = bottom,
        measuredTokens = measuredTokens,
        shareOfAxis = shareOfAxis,
    )
    is ContextAxisBandView.DenseCluster -> ContextAxisColorBand.DenseCluster(
        bounds = ContextAxisHoverBounds(range.startInclusive, range.endExclusive),
        top = top,
        bottom = bottom,
        measuredTokens = measuredTokens,
        shareOfAxis = shareOfAxis,
        positiveCount = positiveCount,
        zeroAreaCount = zeroAreaCount,
        unmeasuredCount = unmeasuredCount,
        dominantColorKey = dominantPaletteKey.toInternalColorKey(),
        isMixedColor = isMixedColor,
        sourceShares = colorShares.map { share ->
            ContextAxisSourceShare(
                colorKey = share.paletteKey.toInternalColorKey(),
                measuredTokens = share.measuredTokens,
                shareOfCluster = share.shareOfCluster,
            )
        },
    )
}

private fun ContextAxisNotchCluster.toPublicNotch(axisHasZeroMeasuredTokens: Boolean): ContextAxisNotchView {
    val publicRange = bounds.toPublicRange()
    val summary = if (axisHasZeroMeasuredTokens) {
        "${ContextInspectionUiSpec.NoMeasuredTokensLabel} · ${formatContextItemCount(publicRange.count)}"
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

private fun entryDisplayLabel(
    key: ContextAxisTargetKey,
    subclass: ContextAxisSubclassKind?,
): String = when (key) {
    is ContextAxisTargetKey.SavedSetting -> when (key.field) {
        ContextSettingField.Instructions -> "Saved Instructions"
        ContextSettingField.Cwd -> "Working Directory"
    }
    is ContextAxisTargetKey.LocalTemplate -> when (key.template) {
        ContextAxisTemplateKind.KodexCli -> "Kodex CLI"
        ContextAxisTemplateKind.BuiltInRuntime -> "Runtime"
        ContextAxisTemplateKind.AcpRuntime -> "Runtime"
    }
    ContextAxisTargetKey.AgentIdentity -> "Agent Identity"
    is ContextAxisTargetKey.CurrentSource -> when (key.kind) {
        ContextAxisWorkspaceSourceKind.Skill -> "Skill #${key.index + 1}"
        ContextAxisWorkspaceSourceKind.AgentsMd -> "AGENTS.md #${key.index + 1}"
    }
    is ContextAxisTargetKey.HistoryItem -> {
        if (subclass == ContextAxisSubclassKind.Handoff ||
            subclass == ContextAxisSubclassKind.Summary ||
            subclass == ContextAxisSubclassKind.NativeArtifact
        ) {
            contextAxisSubclassLabel(subclass)
        } else {
            contextAxisHistoryKindLabel(key.kind)
        }
    }
}

private fun formatSideLabelMetrics(
    measuredTokens: Long,
    shareOfAxis: Double?,
    itemCount: Int,
    unmeasuredCount: Int,
    hasTotalMeasured: Boolean,
    axisHasUnmeasured: Boolean,
): String = buildString {
    if (!hasTotalMeasured) {
        append(ContextInspectionUiSpec.NoMeasuredTokensLabel)
    } else {
        append(formatContextInteger(measuredTokens))
        append(" est. tok")
        formatContextSharePercent(shareOfAxis)?.let { pct ->
            append(" · ")
            append(pct)
            if (axisHasUnmeasured) append(" of measured")
        }
    }
    if (itemCount > 1) {
        append(" · ")
        append(formatContextItemCount(itemCount))
    }
    if (unmeasuredCount > 0) {
        append(" · ")
        append(unmeasuredCount)
        append(" unmeasured")
    }
}
