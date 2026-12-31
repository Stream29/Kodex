package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextItemKind
import io.github.stream29.kodex.agentstorage.contract.ContextMediaCategory
import io.github.stream29.kodex.agentstorage.contract.ContextRestrictedReason
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import kotlin.math.roundToLong

public actual fun contextAxisParentGroupLabel(kind: ContextAxisParentGroupKind): String = when (kind) {
    ContextAxisParentGroupKind.ContextInjectionPrefix -> "Context Injection Prefix"
    ContextAxisParentGroupKind.CompactionPrefix -> "Compaction Prefix"
}

public actual fun contextAxisSubclassLabel(kind: ContextAxisSubclassKind): String = when (kind) {
    ContextAxisSubclassKind.SavedInstructions -> "Saved Instructions"
    ContextAxisSubclassKind.KodexCli -> "Kodex CLI"
    ContextAxisSubclassKind.Runtime -> "Runtime"
    ContextAxisSubclassKind.AgentIdentity -> "Agent Identity"
    ContextAxisSubclassKind.Skills -> "Skills"
    ContextAxisSubclassKind.AgentsMd -> "AGENTS.md"
    ContextAxisSubclassKind.WorkingDirectory -> "Working Directory"
    ContextAxisSubclassKind.RetainedHistory -> "Retained History"
    ContextAxisSubclassKind.Handoff -> "Handoff"
    ContextAxisSubclassKind.Summary -> "Summary"
    ContextAxisSubclassKind.NativeArtifact -> "Native Artifact"
}

public actual fun contextAxisHistoryKindLabel(kind: ContextItemKind): String = when (kind) {
    ContextItemKind.UserMessage -> "User Message"
    ContextItemKind.AssistantMessage -> "Assistant Message"
    ContextItemKind.AgentMessage -> "Agent Message"
    ContextItemKind.ProgressNote -> "Progress Note"
    ContextItemKind.AskUserEvent -> "Form Response"
    ContextItemKind.ScheduleEvent -> "Schedule Event"
    ContextItemKind.SubagentEvent -> "Subagent Event"
    ContextItemKind.SystemEvent -> "System Event"
    ContextItemKind.LegacyDeveloperMessage -> "Legacy Developer Message"
    ContextItemKind.Reasoning -> "Reasoning"
    ContextItemKind.ToolCall -> "Tool Call"
    ContextItemKind.ToolResult -> "Tool Result"
    ContextItemKind.ToolIntent -> "Tool Intent"
    ContextItemKind.HostedTool -> "Hosted Tool"
    ContextItemKind.ExternalTool -> "External Tool"
    ContextItemKind.FallbackTool -> "Fallback Tool"
    ContextItemKind.InvalidToolCall -> "Invalid Tool Call"
    ContextItemKind.CompactionHandoff -> "Handoff"
    ContextItemKind.CompactionSummary -> "Summary"
    ContextItemKind.CompactionNative -> "Native Artifact"
    ContextItemKind.Unknown -> "Unknown Record"
}

public actual fun contextAxisProvenanceLabel(
    key: ContextAxisTargetKey,
    clientVersion: String?,
): String = when (key) {
    is ContextAxisTargetKey.SavedSetting ->
        "Saved settings (#${key.position.commitIndex}:${key.position.partIndex})"
    is ContextAxisTargetKey.LocalTemplate ->
        if (clientVersion != null) "Local client template (v$clientVersion)" else "Local client template"
    ContextAxisTargetKey.AgentIdentity ->
        "Target agent identity"
    is ContextAxisTargetKey.CurrentSource ->
        "Current workspace source (live read)"
    is ContextAxisTargetKey.HistoryItem -> when (key.kind) {
        ContextItemKind.CompactionHandoff ->
            "Rendered from checkpoint (#${key.key.commitIndex}:${key.key.partIndex})"
        else ->
            "Stored history (#${key.key.commitIndex}:${key.key.partIndex})"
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
    return if (cut.ambiguous) "Partial history · $coord" else coord
}

public actual fun contextAxisRunnerBadgeLabel(runner: ContextRunnerKind): String = when (runner) {
    ContextRunnerKind.Responses, ContextRunnerKind.GeminiInteractions -> "Built-in runner"
    ContextRunnerKind.Acp -> "ACP · candidate append only"
}

public actual fun contextInspectionStatusPresentation(
    status: ContextInspectionPanelStatus,
): ContextInspectionStatusPresentation = when (status) {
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
        message = "Timeline changed; refreshing latest context window...",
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

public actual fun contextWorkspaceSourcesPresentation(
    status: ContextWorkspaceSourcesStatus,
): ContextWorkspaceSourcesPresentation = when (status) {
    ContextWorkspaceSourcesStatus.NotLoaded -> ContextWorkspaceSourcesPresentation(
        actionLabel = ContextInspectionUiSpec.ReadCurrentSourcesLabel,
        badgeLabel = null,
        detailMessages = listOf(ContextInspectionUiSpec.DynamicSourcesNotArchivedLabel),
        isLoading = false,
        isError = false,
        canTriggerRead = true,
    )
    ContextWorkspaceSourcesStatus.Loading -> ContextWorkspaceSourcesPresentation(
        actionLabel = "Reading current sources...",
        badgeLabel = null,
        detailMessages = emptyList(),
        isLoading = true,
        isError = false,
        canTriggerRead = false,
    )
    is ContextWorkspaceSourcesStatus.CompleteEmpty -> ContextWorkspaceSourcesPresentation(
        actionLabel = ContextInspectionUiSpec.RefreshCurrentSourcesLabel,
        badgeLabel = formatReadAtBadge("Current sources: 0 items", status.readAtLabel),
        detailMessages = emptyList(),
        isLoading = false,
        isError = false,
        canTriggerRead = true,
    )
    is ContextWorkspaceSourcesStatus.Complete -> ContextWorkspaceSourcesPresentation(
        actionLabel = ContextInspectionUiSpec.RefreshCurrentSourcesLabel,
        badgeLabel = formatReadAtBadge(
            "Current sources: ${formatContextItemCount(status.itemCount)}",
            status.readAtLabel,
        ),
        detailMessages = emptyList(),
        isLoading = false,
        isError = false,
        canTriggerRead = true,
    )
    is ContextWorkspaceSourcesStatus.Partial -> ContextWorkspaceSourcesPresentation(
        actionLabel = ContextInspectionUiSpec.RefreshCurrentSourcesLabel,
        badgeLabel = formatReadAtBadge(
            "Partial current sources: ${formatContextItemCount(status.itemCount)}",
            status.readAtLabel,
        ),
        detailMessages = status.issues.map(::contextWorkspaceSourceIssueLabel),
        isLoading = false,
        isError = false,
        canTriggerRead = true,
    )
    is ContextWorkspaceSourcesStatus.Unavailable -> ContextWorkspaceSourcesPresentation(
        actionLabel = ContextInspectionUiSpec.ReadCurrentSourcesLabel,
        badgeLabel = "Current sources unavailable",
        detailMessages = status.issues.map(::contextWorkspaceSourceIssueLabel),
        isLoading = false,
        isError = true,
        canTriggerRead = true,
    )
    ContextWorkspaceSourcesStatus.SnapshotExpired -> ContextWorkspaceSourcesPresentation(
        actionLabel = ContextInspectionUiSpec.ReadCurrentSourcesLabel,
        badgeLabel = "Current source snapshot expired",
        detailMessages = listOf("Read current sources again to inspect workspace files."),
        isLoading = false,
        isError = false,
        canTriggerRead = true,
    )
    ContextWorkspaceSourcesStatus.AccessDenied -> ContextWorkspaceSourcesPresentation(
        actionLabel = ContextInspectionUiSpec.ReadCurrentSourcesLabel,
        badgeLabel = "Access denied",
        detailMessages = listOf("Workspace source access was denied."),
        isLoading = false,
        isError = true,
        canTriggerRead = false,
    )
    ContextWorkspaceSourcesStatus.Busy -> ContextWorkspaceSourcesPresentation(
        actionLabel = ContextInspectionUiSpec.ReadCurrentSourcesLabel,
        badgeLabel = "Source reader busy",
        detailMessages = listOf("Retry reading current sources shortly."),
        isLoading = false,
        isError = true,
        canTriggerRead = true,
    )
    ContextWorkspaceSourcesStatus.Failed -> ContextWorkspaceSourcesPresentation(
        actionLabel = ContextInspectionUiSpec.ReadCurrentSourcesLabel,
        badgeLabel = "Current sources failed",
        detailMessages = listOf("Failed to read current workspace sources."),
        isLoading = false,
        isError = true,
        canTriggerRead = true,
    )
}

public actual fun formatContextInteger(value: Long): String {
    val negative = value < 0L
    val digits = if (value == Long.MIN_VALUE) "9223372036854775808" else kotlin.math.abs(value).toString()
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

public actual fun formatContextZoomLabel(zoom: Double): String {
    if (!zoom.isFinite() || zoom <= 1.0) return "1x"
    val tenths = (zoom * 10.0).roundToLong()
    val whole = tenths / 10L
    val frac = tenths % 10L
    return if (frac == 0L || whole >= 100L) "${formatContextInteger(whole)}x" else "${formatContextInteger(whole)}.${frac}x"
}

public actual fun buildContextInspectionHeaderState(
    snapshot: ContextAxisViewSnapshot?,
    viewport: ContextAxisViewportState,
    hasNewerHead: Boolean,
    currentSourcesStatus: ContextWorkspaceSourcesStatus,
): ContextInspectionHeaderState {
    val totalSummary = when {
        snapshot == null -> ""
        !snapshot.hasMeasuredTokens -> {
            if (snapshot.entries.isEmpty()) {
                ContextInspectionUiSpec.NoMeasuredTokensLabel
            } else {
                "${ContextInspectionUiSpec.NoMeasuredTokensLabel} · ${formatContextItemCount(snapshot.entries.size)}"
            }
        }
        else -> buildString {
            append(formatContextInteger(snapshot.totalMeasuredTokens))
            append(' ')
            append(ContextInspectionUiSpec.MeterUnitLabel.lowercase())
            if (snapshot.unmeasuredCount > 0) {
                append(" · ")
                append(snapshot.unmeasuredCount)
                append(" unmeasured")
            }
        }
    }
    val canZoom = viewport.canZoomOrPan
    val maxZoom = viewport.totalMass.toDouble()
    return ContextInspectionHeaderState(
        title = ContextInspectionUiSpec.PanelTitle,
        meterLabel = ContextInspectionUiSpec.MeterUnitLabel,
        totalSummaryLabel = totalSummary,
        checkpointLabel = contextAxisCheckpointLabel(snapshot?.cut),
        runnerBadgeLabel = snapshot?.let { contextAxisRunnerBadgeLabel(it.runner) },
        zoomLabel = formatContextZoomLabel(viewport.zoom),
        canZoomIn = canZoom && viewport.zoom < maxZoom - 1e-6,
        canZoomOut = canZoom && !viewport.isFit,
        canResetFit = canZoom && !viewport.isFit,
        hasNewerHead = hasNewerHead,
        currentSources = contextWorkspaceSourcesPresentation(currentSourcesStatus),
    )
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
    alignToBottomOnOpen: Boolean,
    subtitle: String?,
    disclosureNote: String?,
): ContextInspectionHoverPopupState {
    val ordinalLabel = "${target.ordinalInRange} / ${target.rangeCount}"
    val metricLabel = when (val w = entry.weight) {
        is ContextAxisWeightView.Measured -> buildString {
            append(formatContextInteger(w.estimatedTokens))
            append(" est. tok")
            formatContextSharePercent(entry.shareOfAxis)?.let { pct ->
                append(" (")
                append(pct)
                append(')')
            }
        }
        ContextAxisWeightView.ZeroMarker -> "0 area · marker"
        is ContextAxisWeightView.Restricted -> "Unmeasured · restricted"
        is ContextAxisWeightView.Media -> "Unmeasured · media"
        ContextAxisWeightView.Unknown -> "Unmeasured · unknown"
    }
    val footerHint = when (body) {
        is ContextInspectionHoverBodyState.TextBlock -> buildString {
            if (body.lastBlock > 0) {
                append("Block ${body.block + 1} of ${body.lastBlock + 1}")
                if (body.hasNextBlock) append(" · Scroll to continue")
            } else if (target.rangeCount > 1) {
                append("Scroll at edge to inspect next item")
            }
        }.ifEmpty { null }
        is ContextInspectionHoverBodyState.LocalTemplate -> buildString {
            if (body.lastBlock > 0) {
                append("Block ${body.block + 1} of ${body.lastBlock + 1}")
                if (body.hasNextBlock) append(" · Scroll to continue")
            } else if (target.rangeCount > 1) {
                append("Scroll at edge to inspect next item")
            }
        }.ifEmpty { null }
        ContextInspectionHoverBodyState.IdentityMarker,
        is ContextInspectionHoverBodyState.Restricted,
        is ContextInspectionHoverBodyState.Media,
        ContextInspectionHoverBodyState.Unknown ->
            if (target.rangeCount > 1) "Scroll to inspect adjacent items" else null
        ContextInspectionHoverBodyState.Loading,
        ContextInspectionHoverBodyState.InsufficientSpace,
        ContextInspectionHoverBodyState.SnapshotUnavailable,
        ContextInspectionHoverBodyState.SourceUnavailable,
        ContextInspectionHoverBodyState.LoadFailed -> null
    }
    return ContextInspectionHoverPopupState(
        target = target,
        ordinalLabel = ordinalLabel,
        metricLabel = metricLabel,
        provenanceLabel = target.provenanceLabel,
        body = body,
        footerHintLabel = footerHint,
        alignToBottomOnOpen = alignToBottomOnOpen,
        subtitle = subtitle,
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

private fun formatReadAtBadge(prefix: String, readAtLabel: String?): String =
    if (readAtLabel.isNullOrBlank()) prefix else "$prefix · $readAtLabel"
