package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextItemKind
import io.github.stream29.kodex.agentstorage.contract.ContextMediaCategory
import io.github.stream29.kodex.agentstorage.contract.ContextRestrictedReason
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextToolCallFormat
import kotlin.math.abs
import kotlin.math.roundToLong

public actual fun contextAxisParentGroupLabel(kind: ContextAxisParentGroupKind): String = when (kind) {
    ContextAxisParentGroupKind.ContextInjectionPrefix -> "Instructions & sources"
    ContextAxisParentGroupKind.CompactionPrefix -> "Compacted context"
}

public actual fun contextAxisParentGroupShortLabel(kind: ContextAxisParentGroupKind): String = when (kind) {
    ContextAxisParentGroupKind.ContextInjectionPrefix -> "Input"
    ContextAxisParentGroupKind.CompactionPrefix -> "Compacted"
}

public actual fun contextAxisSubclassLabel(kind: ContextAxisSubclassKind): String = when (kind) {
    ContextAxisSubclassKind.SavedInstructions -> "Saved instructions"
    ContextAxisSubclassKind.KodexCli -> "Kodex CLI"
    ContextAxisSubclassKind.Runtime -> "Runtime"
    ContextAxisSubclassKind.AgentIdentity -> "Agent identity"
    ContextAxisSubclassKind.Skills -> "Skills"
    ContextAxisSubclassKind.AgentsMd -> "AGENTS.md"
    ContextAxisSubclassKind.WorkingDirectory -> "Working directory"
    ContextAxisSubclassKind.RetainedHistory -> "Retained"
    ContextAxisSubclassKind.Handoff -> "Handoff"
    ContextAxisSubclassKind.Summary -> "Summary"
    ContextAxisSubclassKind.NativeArtifact -> "Native artifact"
}

public actual fun contextAxisHistoryKindLabel(kind: ContextItemKind): String = when (kind) {
    ContextItemKind.UserMessage -> "User"
    ContextItemKind.AssistantMessage -> "Assistant"
    ContextItemKind.AgentMessage -> "Agent"
    ContextItemKind.ProgressNote -> "Progress"
    ContextItemKind.AskUserEvent -> "Form response"
    ContextItemKind.ScheduleEvent -> "Schedule"
    ContextItemKind.SubagentEvent -> "Subagent"
    ContextItemKind.SystemEvent -> "System"
    ContextItemKind.LegacyDeveloperMessage -> "Legacy developer"
    ContextItemKind.Reasoning -> "Reasoning"
    ContextItemKind.ToolCall -> "Tool call"
    ContextItemKind.ToolResult -> "Tool output"
    ContextItemKind.ToolIntent -> "Tool intent"
    ContextItemKind.HostedTool -> "Hosted tool"
    ContextItemKind.ExternalTool -> "External tool"
    ContextItemKind.FallbackTool -> "Fallback tool"
    ContextItemKind.InvalidToolCall -> "Invalid tool call"
    ContextItemKind.CompactionHandoff -> "Handoff"
    ContextItemKind.CompactionSummary -> "Summary"
    ContextItemKind.CompactionNative -> "Native artifact"
    ContextItemKind.Unknown -> "Unknown"
}

public actual fun contextAxisProvenanceLabel(
    key: ContextAxisTargetKey,
    clientVersion: String?,
): String = when (key) {
    is ContextAxisTargetKey.SavedSetting ->
        "Saved settings #${key.position.commitIndex}:${key.position.partIndex}"
    is ContextAxisTargetKey.LocalTemplate ->
        if (clientVersion != null) "Local template v$clientVersion" else "Local template"
    ContextAxisTargetKey.AgentIdentity ->
        "Target agent identity"
    is ContextAxisTargetKey.CurrentSource ->
        ContextInspectionUiSpec.CurrentWorkspaceLabel
    is ContextAxisTargetKey.HistoryItem -> when (key.kind) {
        ContextItemKind.CompactionHandoff ->
            "Checkpoint #${key.key.commitIndex}:${key.key.partIndex}"
        else ->
            "Stored history #${key.key.commitIndex}:${key.key.partIndex}"
    }
}

public actual fun contextRestrictedReasonLabel(reason: ContextRestrictedReason): String = when (reason) {
    ContextRestrictedReason.EncryptedContent -> "Encrypted content is not displayed."
    ContextRestrictedReason.LegacyDeveloper -> "Legacy developer instructions are withheld."
    ContextRestrictedReason.NativeCompaction -> "Encrypted native compaction artifact is not displayed."
    ContextRestrictedReason.Reasoning -> "Model reasoning is withheld."
    ContextRestrictedReason.SecretOrAmbiguousAsk -> "Secret or ambiguous form answers are withheld."
    ContextRestrictedReason.InlineMediaRejected -> "Inline media payload was rejected."
    ContextRestrictedReason.VisibilityIneligible -> "Content is not eligible for inspection."
}

public actual fun contextMediaPlaceholderLabel(
    category: ContextMediaCategory,
    safeDetail: String?,
): String {
    val base = when (category) {
        ContextMediaCategory.Image -> "Image attachment"
        ContextMediaCategory.GeneratedImage -> "Generated image"
        ContextMediaCategory.Audio -> "Audio attachment"
        ContextMediaCategory.Video -> "Video attachment"
        ContextMediaCategory.Other -> "Media attachment"
    }
    return if (safeDetail.isNullOrBlank()) "$base (binary payload omitted)." else "$base ($safeDetail)."
}

public actual fun contextWorkspaceSourceIssueLabel(issue: ContextWorkspaceSourceIssueCode): String = when (issue) {
    ContextWorkspaceSourceIssueCode.WorkingDirectoryMissing -> "Working directory is missing."
    ContextWorkspaceSourceIssueCode.EnvironmentOffline -> "Authorized environment is offline."
    ContextWorkspaceSourceIssueCode.ScanTruncated -> "Workspace scan was truncated."
    ContextWorkspaceSourceIssueCode.OptionalSourceFailed -> "An optional workspace source could not be read."
    ContextWorkspaceSourceIssueCode.MergeTailDropped -> "Additional workspace sources exceeded merge limits."
    ContextWorkspaceSourceIssueCode.ProjectBudgetTruncated -> "Project instruction files exceeded the 32 KiB budget."
    ContextWorkspaceSourceIssueCode.SnapshotLimitReached -> "Current source snapshot reached item or size limits."
}

public actual fun contextAxisCheckpointLabel(cut: ContextCompactionCut?): String? {
    if (cut == null) return null
    val coord = "Checkpoint #${cut.position.commitIndex}:${cut.position.partIndex}"
    return if (cut.ambiguous) "${ContextInspectionUiSpec.PartialHistoryLabel}  $coord" else coord
}

public actual fun contextInspectionStatusPresentation(
    status: ContextInspectionPanelStatus,
    retryableOverride: Boolean?,
): ContextInspectionStatusPresentation {
    val base = when (status) {
        ContextInspectionPanelStatus.NoAgentSelected -> ContextInspectionStatusPresentation(
            message = "Select an agent to inspect its context window.",
            isError = false,
            canRetry = false,
            clearsAxisState = true,
        )
        ContextInspectionPanelStatus.Loading -> ContextInspectionStatusPresentation(
            message = "Loading context structure...",
            isError = false,
            canRetry = false,
            clearsAxisState = false,
        )
        ContextInspectionPanelStatus.NoCommittedHistory -> ContextInspectionStatusPresentation(
            message = "No committed history",
            isError = false,
            canRetry = false,
            clearsAxisState = false,
        )
        is ContextInspectionPanelStatus.TooManyItems -> ContextInspectionStatusPresentation(
            message = ContextInspectionUiSpec.TooManyItemsLabel,
            isError = true,
            canRetry = false,
            clearsAxisState = true,
        )
        ContextInspectionPanelStatus.TimedOut -> ContextInspectionStatusPresentation(
            message = "Context inspection timed out.",
            isError = true,
            canRetry = true,
            clearsAxisState = false,
        )
        ContextInspectionPanelStatus.AccessDenied -> ContextInspectionStatusPresentation(
            message = "Access denied",
            isError = true,
            canRetry = false,
            clearsAxisState = true,
        )
        ContextInspectionPanelStatus.AuthenticationExpired -> ContextInspectionStatusPresentation(
            message = "Authentication expired. Sign in again to inspect context.",
            isError = true,
            canRetry = false,
            clearsAxisState = true,
        )
        ContextInspectionPanelStatus.AgentUnavailable -> ContextInspectionStatusPresentation(
            message = "Agent is no longer available.",
            isError = true,
            canRetry = false,
            clearsAxisState = true,
        )
        ContextInspectionPanelStatus.ProtocolIncompatible -> ContextInspectionStatusPresentation(
            message = "Client version is incompatible with this server.",
            isError = true,
            canRetry = false,
            clearsAxisState = true,
        )
        ContextInspectionPanelStatus.GenerationChanged -> ContextInspectionStatusPresentation(
            message = "Timeline changed, refreshing latest context window...",
            isError = false,
            canRetry = false,
            clearsAxisState = true,
        )
        ContextInspectionPanelStatus.LoadFailed -> ContextInspectionStatusPresentation(
            message = "Failed to load context structure.",
            isError = true,
            canRetry = true,
            clearsAxisState = false,
        )
    }
    if (retryableOverride == null) return base
    return base.copy(canRetry = !base.clearsAxisState && retryableOverride)
}

public actual fun contextWorkspaceSourcesNoticeOrNull(
    status: ContextWorkspaceSourcesStatus,
): ContextWorkspaceSourcesNotice? = when (status) {
    ContextWorkspaceSourcesStatus.NotLoaded,
    is ContextWorkspaceSourcesStatus.CompleteEmpty,
    is ContextWorkspaceSourcesStatus.Complete,
    -> null
    ContextWorkspaceSourcesStatus.Loading -> ContextWorkspaceSourcesNotice(
        label = "Reading current workspace...",
        isLoading = true,
        isError = false,
        canRetry = false,
    )
    is ContextWorkspaceSourcesStatus.Partial -> ContextWorkspaceSourcesNotice(
        label = "Partial current workspace",
        detailMessages = status.issues.map(::contextWorkspaceSourceIssueLabel),
        isLoading = false,
        isError = false,
        canRetry = false,
    )
    is ContextWorkspaceSourcesStatus.Unavailable -> ContextWorkspaceSourcesNotice(
        label = "Current workspace unavailable",
        detailMessages = status.issues.map(::contextWorkspaceSourceIssueLabel),
        isLoading = false,
        isError = true,
        canRetry = true,
    )
    ContextWorkspaceSourcesStatus.SnapshotExpired -> ContextWorkspaceSourcesNotice(
        label = "Current workspace expired",
        isLoading = false,
        isError = false,
        canRetry = false,
    )
    ContextWorkspaceSourcesStatus.AccessDenied -> ContextWorkspaceSourcesNotice(
        label = "Current workspace access denied",
        isLoading = false,
        isError = true,
        canRetry = false,
    )
    ContextWorkspaceSourcesStatus.Busy -> ContextWorkspaceSourcesNotice(
        label = "Current workspace busy",
        isLoading = false,
        isError = true,
        canRetry = true,
    )
    is ContextWorkspaceSourcesStatus.Failed -> ContextWorkspaceSourcesNotice(
        label = "Current workspace failed",
        isLoading = false,
        isError = true,
        canRetry = status.retryable,
    )
}

public actual fun buildContextInspectionLegendState(
    snapshot: ContextAxisViewSnapshot?,
    supportsHover: Boolean,
    currentSourcesStatus: ContextWorkspaceSourcesStatus,
    isReadingPaused: Boolean,
    hasPendingUpdate: Boolean,
): ContextInspectionLegendState = ContextInspectionLegendState(
    meterUnitLabel = ContextInspectionUiSpec.MeterUnitLabel,
    structureOnlyLabel = if (supportsHover) null else ContextInspectionUiSpec.StructureOnlyNoticeLabel,
    partialHistoryLabel = if (snapshot?.isPartialHistory == true) {
        ContextInspectionUiSpec.PartialHistoryLabel
    } else {
        null
    },
    runnerNoticeLabel = if (snapshot?.runner == ContextRunnerKind.Acp) {
        ContextInspectionUiSpec.AcpCandidateNoticeLabel
    } else {
        null
    },
    sourcesNotice = contextWorkspaceSourcesNoticeOrNull(currentSourcesStatus),
    isReadingPaused = isReadingPaused,
    hasPendingUpdate = hasPendingUpdate,
)

public actual fun formatContextInteger(value: Long): String {
    val negative = value < 0L
    val digits = if (value == Long.MIN_VALUE) "9223372036854775808" else abs(value).toString()
    if (digits.length <= 3) return if (negative) "-$digits" else digits
    return buildString(digits.length + digits.length / 3 + 1) {
        if (negative) append('-')
        val firstGroup = digits.length % 3
        if (firstGroup > 0) {
            append(digits, 0, firstGroup)
        }
        var i = firstGroup
        while (i < digits.length) {
            if (i > 0) append(',')
            append(digits, i, i + 3)
            i += 3
        }
    }
}

public actual fun formatContextCompactInteger(value: Long): String {
    val negative = value < 0L
    val magnitude = if (value == Long.MIN_VALUE) Long.MAX_VALUE else abs(value)
    val prefix = if (negative) "-" else ""
    return when {
        magnitude < 1_000L -> "$prefix$magnitude"
        magnitude < 1_000_000L -> "$prefix${formatScaledCompact(magnitude, 1_000.0, "k")}"
        magnitude < 1_000_000_000L -> "$prefix${formatScaledCompact(magnitude, 1_000_000.0, "M")}"
        else -> "$prefix${formatScaledCompact(magnitude, 1_000_000_000.0, "B")}"
    }
}

public actual fun formatContextItemCount(count: Int): String =
    if (count == 1) "1 item" else "${formatContextInteger(count.toLong())} items"

public actual fun formatContextSharePercent(share: Double?): String? {
    if (share == null || !share.isFinite() || share < 0.0) return null
    val percent = share * 100.0
    if (percent == 0.0) return "0%"
    if (percent < 0.01) return "<0.01%"
    return if (percent < 1.0) {
        val hundredths = (percent * 100.0).roundToLong()
        val whole = hundredths / 100L
        val frac = (hundredths % 100L).toString().padStart(2, '0')
        "$whole.$frac%"
    } else {
        val tenths = (percent * 10.0).roundToLong()
        val whole = tenths / 10L
        val frac = tenths % 10L
        if (frac == 0L) "$whole%" else "$whole.$frac%"
    }
}

public actual fun resolveContextHoverBodyStyle(
    itemKind: ContextItemKind?,
    toolCallFormat: ContextToolCallFormat?,
    body: ContextInspectionHoverBodyState,
): ContextInspectionHoverBodyStyle {
    if (body !is ContextInspectionHoverBodyState.TextBlock) {
        return ContextInspectionHoverBodyStyle.Plain
    }
    return when (toolCallFormat) {
        ContextToolCallFormat.Script -> ContextInspectionHoverBodyStyle.Script
        ContextToolCallFormat.Patch -> ContextInspectionHoverBodyStyle.Patch
        null -> if (itemKind == ContextItemKind.ToolResult) {
            ContextInspectionHoverBodyStyle.ToolOutput
        } else {
            ContextInspectionHoverBodyStyle.Plain
        }
    }
}

public actual fun contextHoverBodySectionHeaderOrNull(
    style: ContextInspectionHoverBodyStyle,
): String? = when (style) {
    ContextInspectionHoverBodyStyle.Plain -> null
    ContextInspectionHoverBodyStyle.Script -> "Script"
    ContextInspectionHoverBodyStyle.Patch -> "Patch"
    ContextInspectionHoverBodyStyle.ToolOutput -> "Tool output"
}

public actual fun immediateContextHoverBodyOrNull(
    entry: ContextAxisEntryView,
): ContextInspectionHoverBodyState? {
    if (entry.key is ContextAxisTargetKey.AgentIdentity) {
        return ContextInspectionHoverBodyState.IdentityMarker
    }
    return when (val weight = entry.weight) {
        is ContextAxisWeightView.Restricted -> ContextInspectionHoverBodyState.Restricted(
            reason = weight.reason,
            explanation = contextRestrictedReasonLabel(weight.reason),
        )
        is ContextAxisWeightView.Media -> ContextInspectionHoverBodyState.Media(
            category = weight.category,
            safeDetail = null,
            explanation = contextMediaPlaceholderLabel(weight.category, safeDetail = null),
        )
        ContextAxisWeightView.Unknown -> ContextInspectionHoverBodyState.Unknown
        is ContextAxisWeightView.Measured, ContextAxisWeightView.ZeroMarker -> null
    }
}

public actual fun buildContextInspectionHoverPopupState(
    target: ContextAxisHoverTargetState,
    entry: ContextAxisEntryView,
    body: ContextInspectionHoverBodyState,
    cut: ContextCompactionCut?,
    toolCallFormat: ContextToolCallFormat?,
    readAtLabel: String?,
    blockIdentity: ContextBlockContentIdentity?,
    lineIndex: ContextBlockLineIndex?,
    canRetryBody: Boolean,
    alignToBottomOnOpen: Boolean,
    disclosureNote: String?,
): ContextInspectionHoverPopupState {
    val hierarchyPath = when {
        entry.parentGroup != null && entry.subclass != null ->
            "${contextAxisParentGroupLabel(entry.parentGroup)} / ${contextAxisSubclassLabel(entry.subclass)}"
        entry.parentGroup != null ->
            contextAxisParentGroupLabel(entry.parentGroup)
        else -> null
    }

    val groupSummaryLabel = formatHoverGroupSummaryOrNull(target.hitContext)

    val checkpointLabel = if (entry.parentGroup == ContextAxisParentGroupKind.CompactionPrefix) {
        contextAxisCheckpointLabel(cut)
    } else {
        null
    }

    val metricLabel = when (val w = entry.weight) {
        is ContextAxisWeightView.Measured -> buildString {
            append(formatContextInteger(w.estimatedTokens))
            append(" estimated tokens")
            formatContextSharePercent(entry.shareOfAxis)?.let { pct ->
                append("   ")
                append(pct)
            }
        }
        ContextAxisWeightView.ZeroMarker -> "Marker (not measured)"
        is ContextAxisWeightView.Restricted -> "Not measured (restricted)"
        is ContextAxisWeightView.Media -> "Not measured (media)"
        ContextAxisWeightView.Unknown -> "Not measured"
    }

    val ordinalLabel = if (target.rangeCount > 1) {
        "${target.ordinalInRange} / ${target.rangeCount}"
    } else {
        null
    }

    val blockPositionLabel = when (body) {
        is ContextInspectionHoverBodyState.TextBlock ->
            if (body.lastBlock > 0) "Block ${body.block + 1}/${body.lastBlock + 1}" else null
        is ContextInspectionHoverBodyState.LocalTemplate ->
            if (body.lastBlock > 0) "Block ${body.block + 1}/${body.lastBlock + 1}" else null
        else -> null
    }

    val itemKind = (entry.key as? ContextAxisTargetKey.HistoryItem)?.kind
    val bodyStyle = resolveContextHoverBodyStyle(itemKind, toolCallFormat, body)
    val bodySectionHeader = contextHoverBodySectionHeaderOrNull(bodyStyle)

    val footerHint = when (body) {
        is ContextInspectionHoverBodyState.TextBlock -> when {
            body.hasNextBlock -> "Scroll to continue"
            target.rangeCount > 1 -> "Scroll at edge to inspect next item"
            else -> null
        }
        is ContextInspectionHoverBodyState.LocalTemplate -> when {
            body.hasNextBlock -> "Scroll to continue"
            target.rangeCount > 1 -> "Scroll at edge to inspect next item"
            else -> null
        }
        ContextInspectionHoverBodyState.IdentityMarker,
        is ContextInspectionHoverBodyState.Restricted,
        is ContextInspectionHoverBodyState.Media,
        ContextInspectionHoverBodyState.Unknown,
        -> if (target.rangeCount > 1) "Scroll to inspect adjacent items" else null
        ContextInspectionHoverBodyState.Loading,
        ContextInspectionHoverBodyState.InsufficientSpace,
        ContextInspectionHoverBodyState.SnapshotUnavailable,
        ContextInspectionHoverBodyState.SourceUnavailable,
        ContextInspectionHoverBodyState.LoadFailed,
        -> null
    }

    return ContextInspectionHoverPopupState(
        target = target,
        title = entry.displayLabel,
        hierarchyPath = hierarchyPath,
        groupSummaryLabel = groupSummaryLabel,
        provenanceLabel = target.provenanceLabel,
        checkpointLabel = checkpointLabel,
        readAtLabel = if (entry.key is ContextAxisTargetKey.CurrentSource) readAtLabel else null,
        metricLabel = metricLabel,
        ordinalLabel = ordinalLabel,
        blockPositionLabel = blockPositionLabel,
        bodyStyle = bodyStyle,
        bodySectionHeader = bodySectionHeader,
        body = body,
        blockIdentity = blockIdentity,
        lineIndex = lineIndex,
        canRetryBody = canRetryBody,
        footerHintLabel = footerHint,
        alignToBottomOnOpen = alignToBottomOnOpen,
        disclosureNote = disclosureNote,
    )
}

public actual fun beginContextHoverCrossAxisBridge(
    state: ContextAxisHoverBridgeState,
): ContextAxisHoverBridgeState {
    val active = state.active ?: return ContextAxisHoverBridgeState.Empty
    if (!state.isMounted || active.originSurface != ContextAxisHoverSurface.SideLabel) {
        return state.copy(isBridgingAcrossAxis = false, deferredCandidate = null)
    }
    return state.copy(
        isBridgingAcrossAxis = true,
        deferredCandidate = null,
    )
}

public actual fun recordContextHoverCrossAxisCandidate(
    state: ContextAxisHoverBridgeState,
    candidate: ContextAxisHoverTargetState?,
): ContextAxisHoverBridgeState {
    if (!state.isBridgingAcrossAxis || state.active == null) return state
    val filtered = candidate?.takeIf { it.targetKey != state.active.targetKey || it.range != state.active.range }
    return state.copy(deferredCandidate = filtered)
}

public actual fun cancelContextHoverCrossAxisBridge(
    state: ContextAxisHoverBridgeState,
): ContextAxisHoverBridgeState = state.copy(
    isBridgingAcrossAxis = false,
    deferredCandidate = null,
)

public actual fun settleContextHoverCrossAxisBridge(
    state: ContextAxisHoverBridgeState,
): ContextAxisHoverTargetState? =
    if (state.isBridgingAcrossAxis) state.deferredCandidate else null

private fun formatHoverGroupSummaryOrNull(hitContext: ContextAxisHoverHitContext): String? = when (hitContext) {
    is ContextAxisHoverHitContext.SingleItem -> null
    is ContextAxisHoverHitContext.ParentGroup -> formatGroupSummaryLine(
        title = "${hitContext.summary.label} (${hitContext.summary.itemCount})",
        measuredTokens = hitContext.summary.measuredTokens,
        shareOfAxis = hitContext.summary.shareOfAxis,
        zeroMeasuredCount = hitContext.summary.zeroMeasuredCount,
        unmeasuredCount = hitContext.summary.unmeasuredCount,
    )
    is ContextAxisHoverHitContext.Subclass -> formatGroupSummaryLine(
        title = "${hitContext.parentShortLabel} / ${hitContext.summary.label} (${hitContext.summary.itemCount})",
        measuredTokens = hitContext.summary.measuredTokens,
        shareOfAxis = hitContext.summary.shareOfAxis,
        zeroMeasuredCount = hitContext.summary.zeroMeasuredCount,
        unmeasuredCount = hitContext.summary.unmeasuredCount,
    )
    is ContextAxisHoverHitContext.DenseCluster -> formatGroupSummaryLine(
        title = "Cluster (${hitContext.itemCount})",
        measuredTokens = hitContext.measuredTokens,
        shareOfAxis = hitContext.shareOfAxis,
        zeroMeasuredCount = 0,
        unmeasuredCount = hitContext.unmeasuredCount,
    )
    is ContextAxisHoverHitContext.EdgeNotch -> buildString {
        append(formatContextItemCount(hitContext.itemCount))
        if (hitContext.unmeasuredCount > 0) {
            append("  ")
            append(hitContext.unmeasuredCount)
            append(" unmeasured")
        } else {
            append("  zero area")
        }
    }
}

private fun formatGroupSummaryLine(
    title: String,
    measuredTokens: Long,
    shareOfAxis: Double?,
    zeroMeasuredCount: Int,
    unmeasuredCount: Int,
): String = buildString {
    append(title)
    when {
        measuredTokens > 0L -> {
            append("   ")
            append(formatContextInteger(measuredTokens))
            append(" estimated tokens")
            formatContextSharePercent(shareOfAxis)?.let { pct ->
                append("   ")
                append(pct)
            }
            if (unmeasuredCount > 0) {
                append("   (")
                append(unmeasuredCount)
                append(" unmeasured)")
            }
        }
        unmeasuredCount > 0 -> append("   unmeasured")
        zeroMeasuredCount > 0 -> {
            append("   0 estimated tokens")
            formatContextSharePercent(shareOfAxis)?.let { pct ->
                append("   ")
                append(pct)
            }
        }
        else -> append("   marker")
    }
}

private fun formatScaledCompact(value: Long, divisor: Double, suffix: String): String {
    val scaled = value.toDouble() / divisor
    if (scaled >= 100.0) {
        return "${scaled.roundToLong()}$suffix"
    }
    val tenths = (scaled * 10.0).roundToLong()
    val whole = tenths / 10L
    val frac = tenths % 10L
    return if (frac == 0L) "$whole$suffix" else "$whole.$frac$suffix"
}
