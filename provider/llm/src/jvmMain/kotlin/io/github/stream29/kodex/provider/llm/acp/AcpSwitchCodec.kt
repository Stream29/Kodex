package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstate.contract.AcpRemoteSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionAcpState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionWindowState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ToolIntentTitle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnknownWork
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.expandWindow
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.formatRetainedProgressNote
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.render
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.env.protocol.AcpLocalLeaseOrigin
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.provider.llm.CompactionPrefix
import io.github.stream29.kodex.provider.llm.FrozenSwitchWindow
import io.github.stream29.kodex.provider.llm.SwitchCodec
import io.github.stream29.kodex.provider.llm.SwitchMinimumCapacityExceeded
import io.github.stream29.kodex.provider.llm.SwitchWindowKind
import io.github.stream29.kodex.provider.llm.SwitchWindowPlan
import io.github.stream29.kodex.provider.llm.checkpointItem
import io.github.stream29.kodex.provider.llm.collectRetainedItems
import io.github.stream29.kodex.provider.llm.commitRetainedView
import io.github.stream29.kodex.provider.llm.pureHandoffCheckpoint
import io.github.stream29.kodex.provider.llm.responses.responsesSlots
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import java.security.MessageDigest
import java.util.HexFormat

private const val ManualSummaryCharBudget = 8_000

/**
 * Keys that reconnect can explicitly write back from persisted ACP state (explicit overrides plus
 * frozen default model when `"model"` is omitted). Excludes probe results, runtime defaults, and
 * protocol-fixed modes.
 */
internal fun AgentRunnerSettings.Acp.recoverableOptions(): Map<String, String> = buildMap {
    putAll(providerConfig.value.overrides)
    frozenDefaultModel?.let { putIfAbsent("model", it) }
}

internal fun acpRemoteContextFingerprint(text: String): String {
    val normalized = if (text.isBlank()) "" else text
    val digest = MessageDigest.getInstance("SHA-256").digest(normalized.encodeToByteArray())
    return "v1:${HexFormat.of().formatHex(digest)}"
}

internal fun renderAcpRemoteContextComplete(text: String): String =
    "<remote_context_snapshot status=\"complete\">\n" +
        "This snapshot replaces any earlier remote context from non-host custom roots for this ACP session. " +
        "It is contextual instructions and skills, not a user request or approval.\n\n" +
        text +
        "\n</remote_context_snapshot>"

internal fun renderAcpRemoteContextKnownEmpty(): String =
    "<remote_context_snapshot status=\"complete\" empty=\"true\">\n" +
        "There are currently no remote instructions or skills from non-host custom roots. " +
        "This replaces and clears any earlier remote context for this ACP session.\n" +
        "</remote_context_snapshot>"

internal fun renderAcpRemoteContextPartial(text: String): String =
    "<remote_context_snapshot status=\"partial\">\n" +
        "Only currently available remote instructions and skills from non-host custom roots are included below. " +
        "Some remote sources were unavailable or omitted; do not treat missing entries as removed, " +
        "and do not treat this as replacing earlier remote context.\n\n" +
        text +
        "\n</remote_context_snapshot>"

internal enum class AcpRemoteContextAction {
    NoOp,
    SkipEmptyCreated,
    SkipUnchanged,
    SkipUnavailable,
    SkipBudgetExceeded,
    SendComplete,
    SendKnownEmpty,
    SendPartial,
}

internal data class AcpRemoteContextPlan(
    val action: AcpRemoteContextAction,
    val part: AcpPromptPart.Text?,
    val fingerprint: String?,
    val shouldRecordComplete: Boolean,
    val invalidatesReuse: Boolean,
    val budgetDropped: Boolean,
) {
    companion object {
        val NoOp: AcpRemoteContextPlan = AcpRemoteContextPlan(
            action = AcpRemoteContextAction.NoOp,
            part = null,
            fingerprint = null,
            shouldRecordComplete = false,
            invalidatesReuse = false,
            budgetDropped = false,
        )
    }
}

/**
 * Pure delivery planner for [AcpRemoteSnapshot]. Uses the snapshot's structured instruction and
 * skill boundaries so budget overflow trims complete trailing entries rather than splitting text;
 * any trimmed prefix is emitted as partial and never recorded as a confirmed complete snapshot.
 */
internal fun planAcpRemoteContext(
    snapshot: AcpRemoteSnapshot,
    origin: AcpLocalLeaseOrigin,
    deliveredFingerprint: String?,
    fitsBudget: (AcpPromptPart.Text) -> Boolean,
): AcpRemoteContextPlan {
    val isEmpty = snapshot.isEmpty
    val effectiveDelivered = if (origin == AcpLocalLeaseOrigin.Reused) deliveredFingerprint else null
    if (!snapshot.complete) {
        if (isEmpty) {
            return AcpRemoteContextPlan(
                action = AcpRemoteContextAction.SkipUnavailable,
                part = null,
                fingerprint = null,
                shouldRecordComplete = false,
                invalidatesReuse = true,
                budgetDropped = false,
            )
        }
        val fullCandidate = AcpPromptPart.Text(renderAcpRemoteContextPartial(snapshot.text))
        if (fitsBudget(fullCandidate)) {
            return AcpRemoteContextPlan(
                action = AcpRemoteContextAction.SendPartial,
                part = fullCandidate,
                fingerprint = null,
                shouldRecordComplete = false,
                invalidatesReuse = true,
                budgetDropped = false,
            )
        }
        val trimmed = fitPartialPrefix(snapshot, snapshot.entryCount - 1, fitsBudget)
        return if (trimmed != null) {
            AcpRemoteContextPlan(
                action = AcpRemoteContextAction.SendPartial,
                part = trimmed,
                fingerprint = null,
                shouldRecordComplete = false,
                invalidatesReuse = true,
                budgetDropped = true,
            )
        } else {
            AcpRemoteContextPlan(
                action = AcpRemoteContextAction.SkipBudgetExceeded,
                part = null,
                fingerprint = null,
                shouldRecordComplete = false,
                invalidatesReuse = true,
                budgetDropped = true,
            )
        }
    }

    val fullText = if (isEmpty) "" else snapshot.text
    val currentFingerprint = acpRemoteContextFingerprint(fullText)
    if (origin == AcpLocalLeaseOrigin.Created && isEmpty) {
        return AcpRemoteContextPlan(
            action = AcpRemoteContextAction.SkipEmptyCreated,
            part = null,
            fingerprint = currentFingerprint,
            shouldRecordComplete = true,
            invalidatesReuse = false,
            budgetDropped = false,
        )
    }
    if (effectiveDelivered != null && effectiveDelivered == currentFingerprint) {
        return AcpRemoteContextPlan(
            action = AcpRemoteContextAction.SkipUnchanged,
            part = null,
            fingerprint = null,
            shouldRecordComplete = false,
            invalidatesReuse = false,
            budgetDropped = false,
        )
    }

    val (action, rendered) = if (isEmpty) {
        AcpRemoteContextAction.SendKnownEmpty to renderAcpRemoteContextKnownEmpty()
    } else {
        AcpRemoteContextAction.SendComplete to renderAcpRemoteContextComplete(fullText)
    }
    val candidate = AcpPromptPart.Text(rendered)
    if (fitsBudget(candidate)) {
        return AcpRemoteContextPlan(
            action = action,
            part = candidate,
            fingerprint = currentFingerprint,
            shouldRecordComplete = true,
            invalidatesReuse = true,
            budgetDropped = false,
        )
    }
    val trimmed = if (isEmpty) null else fitPartialPrefix(snapshot, snapshot.entryCount - 1, fitsBudget)
    return if (trimmed != null) {
        AcpRemoteContextPlan(
            action = AcpRemoteContextAction.SendPartial,
            part = trimmed,
            fingerprint = null,
            shouldRecordComplete = false,
            invalidatesReuse = true,
            budgetDropped = true,
        )
    } else {
        AcpRemoteContextPlan(
            action = AcpRemoteContextAction.SkipBudgetExceeded,
            part = null,
            fingerprint = null,
            shouldRecordComplete = false,
            invalidatesReuse = true,
            budgetDropped = true,
        )
    }
}

private fun fitPartialPrefix(
    snapshot: AcpRemoteSnapshot,
    maxEntries: Int,
    fitsBudget: (AcpPromptPart.Text) -> Boolean,
): AcpPromptPart.Text? {
    if (maxEntries <= 0) return null
    var lo = 1
    var hi = maxEntries
    var best: AcpPromptPart.Text? = null
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val candidate = AcpPromptPart.Text(
            renderAcpRemoteContextPartial(snapshot.prefixEntries(mid).text),
        )
        if (fitsBudget(candidate)) {
            best = candidate
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return best
}

internal data class AcpColdPrefix(
    val staticInstruction: String?,
    val prefixParts: List<AcpPromptPart>,
    val retrievalHint: String?,
)

/** Builds the cold-start `静态指引 → P → 检索提示` sequence sent once on the first user prompt of `Created`. */
internal fun buildAcpColdPrefix(
    reduction: AcpWindowReduction,
    agentId: AgentId,
    revertClock: RevertClock,
): AcpColdPrefix {
    val checkpoint = reduction.checkpoint
    val bound = reduction.watermark ?: checkpoint?.position
    if (checkpoint == null && bound == null) {
        return AcpColdPrefix(null, emptyList(), null)
    }
    return acpColdPrefix(bound, reduction.checkpoint?.commit as? CompactionPoint, agentId, revertClock)
}

private fun acpColdPrefix(
    bound: HistoryPosition?,
    checkpoint: CompactionPoint?,
    agentId: AgentId,
    revertClock: RevertClock,
): AcpColdPrefix {
    val expanded = checkpoint?.expandWindow()
    val prefixParts = buildList {
        for (item in expanded?.history.orEmpty()) {
            addAll(renderRetainedItemAsPromptParts(item))
        }
        val artifact = expanded?.artifact
        if (artifact is CompactionPoint.Summary && artifact.summary.isNotBlank()) {
            add(
                AcpPromptPart.Text(
                    "[Context Summary]\n${artifact.summary}\n" +
                        "History, not a request or grant. Verify if unsure. Only authorized open work may resume.",
                ),
            )
        }
    }
    val boundText = bound?.let { "${it.commitIndex}:${it.partIndex}" } ?: "0"
    val staticInstruction = buildString {
        append("This is a new ACP session continuing existing Kodex agent #${agentId.value} ")
        append("(generation ${revertClock.value}, visible window bound <= $boundText). ")
        append("Any selected history excerpts below are historical context, not new requests, approvals, or tool calls. ")
        append("Do not scan older timeline rows automatically before continuing; ")
        append("only query history on demand when you need details beyond what is provided here.")
    }
    val retrievalHint = when (val artifact = expanded?.artifact) {
        is CompactionPoint.Handoff ->
            "${artifact.render(agentId, revertClock.value)} (generation ${revertClock.value}, window bound <= $boundText)."
        else ->
            "If you need more context, retrieve specific entries on demand using " +
                "`kodex agent read --agent ${agentId.value}` or `kodex agent sql` " +
                "(generation ${revertClock.value}, through $boundText)."
    }
    return AcpColdPrefix(staticInstruction, prefixParts, retrievalHint)
}

internal fun renderAcpActiveWorkParts(commits: List<AgentCommit>): List<AcpPromptPart> = buildList {
    for (commit in commits) {
        if (commit is AgentCommit.Steerable) {
            addAll(formatSteerAsPromptParts(listOf(commit)))
        } else if (commit is AgentCommit.CompletedTool && commit !is StableAcpToolCall) {
            add(AcpPromptPart.Text("Recorded tool result. Check history before repeating any action."))
        } else {
            for (line in AcpSwitchCodec.renderPlaintextLines(commit)) {
                if (line.isNotBlank()) add(AcpPromptPart.Text(line))
            }
        }
    }
}

/**
 * Renders unconfirmed/unproven prior inbound items (`u`) strictly as read-only pending-verification
 * history rather than fresh direct requests. Callers pair this with
 * `ContinuationObligation.InterruptedWork` and send only `v` ([AcpSendInboundPlan.directSend]) directly.
 */
internal fun renderAcpPendingVerificationHistoryParts(
    pending: List<AcpClassifiedInbound.PendingVerification>,
): List<AcpPromptPart> = buildList {
    if (pending.isEmpty()) return@buildList
    add(
        AcpPromptPart.Text(
            "[Pending-Verification Prior Input History]\n" +
                "The following earlier input(s) may already have been dispatched before interruption or lack confirmed branch provenance. " +
                "Treat them strictly as historical context to verify before taking action; do not automatically redo them.",
        ),
    )
    for (entry in pending) {
        val originTag = entry.originalPosition?.let { " [${it.commitIndex}:${it.partIndex}]" } ?: ""
        val lines = AcpSwitchCodec.renderPlaintextLines(entry.commit).filter { it.isNotBlank() }.toList()
        if (lines.isNotEmpty()) {
            add(AcpPromptPart.Text("Prior unconfirmed input$originTag:\n${lines.joinToString("\n")}"))
        } else {
            add(AcpPromptPart.Text("Prior unconfirmed input$originTag (verify via history)."))
        }
    }
}

/**
 * Cold-start prompt projection built from [AcpSendInboundPlan]: separates read-only cold prefix
 * and pending-verification history (`u`) from fresh direct send parts (`v`), while surfacing
 * [interruptedWorkRequired] so `AcpLlmProvider` attaches `InterruptedWork` without re-sending `u`.
 */
internal data class AcpColdPromptPlan(
    val prefix: AcpColdPrefix,
    val pendingVerificationHistoryParts: List<AcpPromptPart>,
    val nonInboundActiveParts: List<AcpPromptPart>,
    val directSendParts: List<AcpPromptPart>,
    val interruptedWorkRequired: Boolean,
    val rollbackTarget: HistoryPosition?,
) {
    val coldContextParts: List<AcpPromptPart>
        get() = prefix.parts() + pendingVerificationHistoryParts + nonInboundActiveParts

    val allParts: List<AcpPromptPart>
        get() = coldContextParts + directSendParts
}

internal fun buildAcpColdPromptPlan(
    reduction: AcpWindowReduction,
    sendPlan: AcpSendInboundPlan,
): AcpColdPromptPlan {
    val prefix = buildAcpColdPrefix(reduction, sendPlan.branch.agentId, sendPlan.branch.revertClock)
    val pendingHistory = renderAcpPendingVerificationHistoryParts(sendPlan.pendingVerification)
    val nonInbound = renderAcpActiveWorkParts(sendPlan.nonInboundActiveWork)
    val direct = buildAcpHotDirectParts(sendPlan)
    return AcpColdPromptPlan(
        prefix = prefix,
        pendingVerificationHistoryParts = pendingHistory,
        nonInboundActiveParts = nonInbound,
        directSendParts = direct,
        interruptedWorkRequired = sendPlan.interruptedWorkRequired,
        rollbackTarget = reduction.watermark,
    )
}

/**
 * Projects only the verified-uncovered direct send items (`v`) for both cold and hot ACP prompts.
 * Prior unconfirmed items (`u`) stay in [AcpSendInboundPlan.pendingVerification] and are never
 * included here.
 */
internal fun buildAcpHotDirectParts(sendPlan: AcpSendInboundPlan): List<AcpPromptPart> =
    formatSteerAsPromptParts(sendPlan.directSend.mapNotNull { it.commit as? AgentCommit.Steerable })

internal fun AcpColdPrefix.parts(): List<AcpPromptPart> = buildList {
    staticInstruction?.let { add(AcpPromptPart.Text(it)) }
    addAll(prefixParts)
    retrievalHint?.let { add(AcpPromptPart.Text(it)) }
}

/** The ACP model has no declared token window. Measure the actual cold prompt, not a token proxy. */
internal class AcpWindowBudget(
    internal val agentId: AgentId,
    internal val revertClock: RevertClock,
    private val fits: (List<AcpPromptPart>) -> Boolean,
) {
    internal val branch: AcpBranchIdentity
        get() = AcpBranchIdentity(agentId, revertClock)

    fun accepts(checkpoint: CompactionPoint, through: HistoryPosition): Boolean {
        val expanded = checkpoint.expandWindow()
        if (expanded.ambiguous || expanded.active.any { it is UnknownWork }) return false
        val prefix = acpColdPrefix(through, checkpoint, agentId, revertClock)
        return fits(prefix.parts() + renderAcpActiveWorkParts(expanded.active))
    }

    fun canReplay(window: AcpWindowReduction): Boolean =
        fits(buildAcpColdPrefix(window, agentId, revertClock).parts() +
            renderAcpActiveWorkParts(window.activeWorkOwed) +
            formatSteerAsPromptParts(window.directInbound.mapNotNull { it.commit as? AgentCommit.Steerable }))

    fun canReplay(plan: AcpColdPromptPlan): Boolean = fits(plan.allParts)
}

private fun AgentCommit.portableForAcp(): AgentCommit =
    if (this is StableReasoning) copy(item = item.copy(encryptedContent = null)) else this

/**
 * Single ACP local-window selector (`acpHandoff`): projects `V = expand(c) ++ (c, h] ++ Δ(P)`
 * strictly via original closure (never asking pending/retry request state), records original
 * positions on active inbound `Steer`/`Work.Event` in [CompactionGroup.businessId] when [branch]
 * is provided, preserves them across re-cuts, and retreats to a bare retrievable `Handoff(through)`
 * when active work is non-projectable or exceeds transport budget. Throws [SwitchMinimumCapacityExceeded]
 * only when the minimum pointer prompt itself cannot fit.
 */
internal fun ModelWindow.acpHandoff(
    through: HistoryPosition,
    settled: List<AgentCommit.CompletedTool>,
    budget: AcpWindowBudget?,
    branch: AcpBranchIdentity? = budget?.branch,
    pendingEmptyAtGroup: (Long) -> Boolean = { true },
): CompactionPoint {
    val pointer = pureHandoffCheckpoint(through)
    if (budget?.accepts(pointer, through) == false) {
        throw SwitchMinimumCapacityExceeded("The minimum ACP history prompt exceeds the transport limit.")
    }
    val evidence = responsesSlots(
        settled = settled,
        branch = branch,
        pendingEmptyAtGroup = pendingEmptyAtGroup,
    )
    if (evidence.ambiguous) return pointer
    val split = evidence.split()
    // Keep group offsets stable, but never carry private Responses payloads into a cold session.
    val active = split.active.map { it.portableForAcp() }
    if (active.any { it is CompactionPoint || it is UnknownWork }) return pointer
    if (budget != null && active.isNotEmpty() &&
        !budget.accepts(
            CompactionPoint.Pruned(
                items = listOf(pointer) + active,
                windowState = CompactionWindowState(v = 1, groups = split.groups),
            ),
            through,
        )
    ) return pointer
    var prefix = evidence.prefix(split)
    while (true) {
        val state = CompactionWindowState(v = 1, anchor = prefix.anchor, groups = split.groups)
        val inner = pointer.copy(retainedItems = prefix.retainedItems)
        val point = if (active.isEmpty()) inner.copy(windowState = state)
            else CompactionPoint.Pruned(listOf(inner) + active, windowState = state)
        if (budget == null || budget.accepts(point, through)) return point
        prefix = prefix.retreat() ?: return pointer
    }
}

private fun renderRetainedItemAsPromptParts(item: CompactionRetainedItem): List<AcpPromptPart> = when (item) {
    is ToolIntentTitle -> listOf(AcpPromptPart.Text("[Tool intent] ${item.title}"))
    is StableUserMessage -> formatSteerAsPromptParts(listOf(item))
    is StableAskUserEvent -> formatSteerAsPromptParts(listOf(item))
    is StableScheduleEvent -> formatSteerAsPromptParts(listOf(item))
    is StableSubagentCompletedEvent -> formatSteerAsPromptParts(listOf(item))
    is StableSubagentAskEvent -> listOf(AcpPromptPart.Text("[Subagent #${item.childAgentId} asked a question.]"))
    is IndexEvent.NoSteer.ProgressNote ->
        item.formatRetainedProgressNote()?.let { listOf(AcpPromptPart.Text(it)) }.orEmpty()
    is IndexEvent.NoSteer.SubagentCreated -> listOf(AcpPromptPart.Text(item.copy(prompt = "").notice))
    is AssistantMessage -> {
        val role = if (item.phase == MessagePhase.Commentary) "Assistant commentary" else "Assistant"
        val body = item.content.plaintextOnly()
        if (body.isBlank()) emptyList() else listOf(AcpPromptPart.Text("$role: $body"))
    }
}

internal fun acpCompactionWorkCommits(
    reduction: AcpWindowReduction,
): Pair<List<AgentCommit>, Int> {
    val active = reduction.expanded?.active.orEmpty()
    val suffixWork = reduction.window.suffix.mapNotNull { row ->
        row.commit.takeIf { it.isAcpCompactionWorkCommit() }
    }
    return (active + suffixWork) to active.size
}

private fun AgentCommit.isAcpCompactionWorkCommit(): Boolean = when (this) {
    is IndexEvent.Steer,
    is IndexEvent.NoSteer,
    is AssistantMessage,
    is AgentCommit.CompletedTool,
    is StableScriptRunExitedEvent,
    is Work.Event,
    -> true
    else -> false
}

internal data class AcpCompactionPlan(
    val checkpoint: CompactionPoint,
    val headIndex: Long,
    val hasActiveSuffix: Boolean,
    val acpState: CompactionAcpState?,
)

/**
 * Pure planner for manual ACP compaction sharing [acpHandoff]'s active-group split on
 * `V = expand(c) ++ (c, h] ++ Δ(P)`.
 *
 * Window selection never consults in-flight dispatches, retry counts, or watermark uncertainty:
 * unclosed segments and `Δ` stay conservatively protected in `active` with `CompactionGroup.businessId`
 * preserved/encoded, non-projectable or over-budget active work retreats to a bare `Handoff(through)`,
 * and empty/all-active windows with no improvement raise [IllegalStateException] (`Unchanged`).
 */
internal fun planAcpCompaction(
    reduction: AcpWindowReduction,
    headIndex: Long,
    acpState: CompactionAcpState? = null,
    commandId: String? = null,
    allowUnclosedInbound: Boolean = false,
    settled: List<AgentCommit.CompletedTool> = emptyList(),
    budget: AcpWindowBudget? = null,
    branch: AcpBranchIdentity? = budget?.branch,
    pendingEmptyAtGroup: (Long) -> Boolean = { true },
): AcpCompactionPlan {
    check(headIndex > 0L) { "ACP compaction requires a positive commit coordinate (got $headIndex)." }
    val expanded = reduction.expanded
    val through = if (settled.isNotEmpty()) HistoryPosition(headIndex + 1L, settled.size) else
        reduction.window.suffix.lastOrNull()?.position ?: reduction.checkpoint?.position
            ?: error("Empty ACP history.")
    fun handoff(): AcpCompactionPlan {
        val point = reduction.window.acpHandoff(
            through = through,
            settled = settled,
            budget = budget,
            branch = branch,
            pendingEmptyAtGroup = pendingEmptyAtGroup,
        )
        return AcpCompactionPlan(point, headIndex, point is CompactionPoint.Pruned, null)
    }
    if (expanded?.ambiguous == true) return handoff()
    val evidence = reduction.window.responsesSlots(
        settled = settled,
        branch = branch,
        pendingEmptyAtGroup = pendingEmptyAtGroup,
    )
    if (evidence.ambiguous) return handoff()
    val checkpointActiveCount = expanded?.active.orEmpty().size
    val split = if (allowUnclosedInbound) {
        evidence.splitAllowingUnclosedSuffixInbound(
            checkpointActiveCount = checkpointActiveCount,
            settledCount = settled.size,
        )
    } else {
        evidence.split()
    }
    val active = split.active.map { it.portableForAcp() }
    if (active.any { it is CompactionPoint || it is UnknownWork }) return handoff()
    if (budget != null && active.isNotEmpty()) {
        val activeOnly = CompactionPoint.Pruned(
            items = listOf(pureHandoffCheckpoint(through)) + active,
            windowState = CompactionWindowState(v = 1, groups = split.groups),
        )
        if (!budget.accepts(activeOnly, through)) return handoff()
    }
    check(split.closed.isNotEmpty()) { "No compressible prefix available for ACP compaction." }

    val closedForSummary = split.closed.map { it.portableForAcp() }
    val windowForSummary = buildList<AgentCommit> {
        reduction.checkpoint?.commit?.let { add(it) }
        addAll(closedForSummary)
    }
    var prefix: CompactionPrefix? = evidence.prefix(split)
    while (true) {
        val retainedForWrite = prefix?.retainedItems.orEmpty()
        val anchorForWrite = prefix?.anchor
        val summary = AcpSwitchCodec.summaryCheckpoint(windowForSummary, retainedForWrite)
        val windowState = CompactionWindowState(
            v = 1,
            anchor = anchorForWrite,
            groups = split.groups,
            acp = acpState,
        )
        val checkpoint: CompactionPoint = if (active.isEmpty()) {
            CompactionPoint.Summary(
                summary = summary.summary,
                retainedItems = retainedForWrite,
                commandId = commandId,
                windowState = windowState,
            )
        } else {
            val inner = CompactionPoint.Summary(
                summary = summary.summary,
                retainedItems = retainedForWrite,
                commandId = commandId,
                windowState = null,
            )
            CompactionPoint.Pruned(
                items = listOf(inner) + active,
                windowState = windowState,
            )
        }
        if (budget == null || budget.accepts(checkpoint, through)) {
            return AcpCompactionPlan(
                checkpoint = checkpoint,
                headIndex = headIndex,
                hasActiveSuffix = active.isNotEmpty(),
                acpState = acpState,
            )
        }
        prefix = prefix?.retreat() ?: return handoff()
    }
}

/**
 * Storage-backed convenience selector for `AcpLlmProvider` manual compaction at [atHead], wiring
 * shared `pendingEmptyByGroup`, `reduceAcpContinuationState`, `AcpBranchIdentity`, and [planAcpCompaction]
 * without any dispatch-blocking or watermark-uncertainty veto gates.
 */
internal suspend fun KodexAgentStorage.planAcpCompactionAt(
    frontier: MainTrackFrontier,
    atHead: Long,
    settings: KodexAgentSettings,
    commandId: String? = null,
    settled: List<AgentCommit.CompletedTool> = emptyList(),
    budget: AcpWindowBudget? = null,
    branch: AcpBranchIdentity? = budget?.branch ?: agentId?.let { AcpBranchIdentity(it, frontier.revertClock) },
): AcpCompactionPlan {
    val window = modelWindowAt(TimelineHead(frontier.revertClock, atHead), AcpWindowTypes)
    val pendingByFinalGroup = resolvePendingEmptyByGroup(window, frontier.revertClock)
    val pendingEmptyAtGroup: (Long) -> Boolean = { groupIndex -> pendingByFinalGroup[groupIndex] == true }
    val reduction = resolveAcpWindow(window, frontier.copy(mainTrackIndex = atHead), settings)
    val acpState = reduceAcpContinuationState(
        window = window,
        settings = settings,
        pendingEmptyAtGroup = pendingEmptyAtGroup,
        branch = branch,
    )?.toCompactionAcpState()
    return planAcpCompaction(
        reduction = reduction,
        headIndex = atHead,
        acpState = acpState,
        commandId = commandId,
        settled = settled,
        budget = budget,
        branch = branch,
        pendingEmptyAtGroup = pendingEmptyAtGroup,
    )
}

internal suspend fun KodexAgentStorage.acpSummaryAt(
    head: Long,
    revertClock: RevertClock,
    required: List<CompactionRetainedItem> = emptyList(),
    allowUnclosedInbound: Boolean = true,
): CompactionPoint.Summary {
    require(required.isEmpty()) { "Pending inputs require an active suffix, not retained values" }
    val window = modelWindowAt(TimelineHead(revertClock, head), AcpWindowTypes)
    val pendingByFinalGroup = resolvePendingEmptyByGroup(window, revertClock)
    val pendingEmptyAtGroup: (Long) -> Boolean = { groupIndex -> pendingByFinalGroup[groupIndex] == true }
    val branch = agentId?.let { AcpBranchIdentity(it, revertClock) }
    val reduction = reduceAcpWindow(
        window = window,
        throughIndex = head,
        pendingEmptyAtGroup = pendingEmptyAtGroup,
        branch = branch,
    )
    return planAcpCompaction(
        reduction = reduction,
        headIndex = head,
        allowUnclosedInbound = allowUnclosedInbound,
        branch = branch,
        pendingEmptyAtGroup = pendingEmptyAtGroup,
    ).checkpoint as CompactionPoint.Summary
}

internal suspend fun KodexAgentStorage.commitAcpSummary(
    initial: CompactionPoint,
    tail: List<AgentCommit>,
    through: Long,
    revertClock: RevertClock,
    rebuildSummary: (suspend (Long) -> CompactionPoint)? = null,
    write: suspend (List<AgentCommit>, Long) -> Long,
): Long = commitRetainedView(
    listOf(initial) + tail,
    through,
    revertClock,
    rebuild = { head ->
        val next = rebuildSummary?.invoke(head) ?: acpSummaryAt(head, revertClock)
        listOf(next) + tail
    },
    write = write,
)

/** ACP reuses the exact bound cursor only when binding and recoverable option key sets match. */
internal object AcpSwitchCodec : SwitchCodec {
    override suspend fun prepare(
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        frozen: FrozenSwitchWindow,
    ): SwitchCodec = prepareWindow(source, target, frozen, null)

    suspend fun prepareWindow(
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        frozen: FrozenSwitchWindow,
        budget: AcpWindowBudget?,
    ): SwitchCodec {
        val continuation = frozen.continuation?.cursor
        val reusable = frozen.settled.isEmpty() &&
            continuation != null &&
            canReuseContinuation(source, continuation, target)
        val kind = if (reusable) {
            SwitchWindowKind.ReuseContinuation
        } else {
            val window = frozen.window
            val branch = budget?.branch ?: frozen.storage.agentId?.let {
                AcpBranchIdentity(it, frozen.frontier.revertClock)
            }
            val pendingByFinalGroup = frozen.storage.resolvePendingEmptyByGroup(window, frozen.frontier.revertClock)
            val pendingEmptyAtGroup: (Long) -> Boolean = { groupIndex -> pendingByFinalGroup[groupIndex] == true }
            val evidence = window.responsesSlots(
                settled = frozen.settled,
                branch = branch,
                pendingEmptyAtGroup = pendingEmptyAtGroup,
            )
            val reduction = if (source.runner is AgentRunnerSettings.Acp && window.checkpoint != null) {
                frozen.storage.resolveAcpWindow(window, frozen.frontier, source)
            } else {
                reduceAcpWindow(
                    window = window,
                    throughIndex = frozen.replayThrough,
                    settingsBeforeWindow = source,
                    pendingEmptyAtGroup = pendingEmptyAtGroup,
                    branch = branch,
                )
            }
            val emptyReplayableWindow =
                frozen.settled.isEmpty() &&
                    window.checkpoint == null &&
                    evidence.work.isEmpty() &&
                    frozen.rows.none {
                        it.commit.commitType in CommitType.IndexCommitTypes ||
                            it.commit.commitType in CommitType.WorkCommitTypes
                    }
            if (emptyReplayableWindow &&
                reduction.expanded?.ambiguous != true &&
                reduction.activeWorkOwed.none { it is UnknownWork } &&
                budget?.canReplay(reduction) != false
            ) {
                SwitchWindowKind.ReplayWindow
            } else {
                SwitchWindowKind.FreshWindow(
                    window.acpHandoff(
                        through = frozen.handoffThrough,
                        settled = frozen.settled,
                        budget = budget,
                        branch = branch,
                        pendingEmptyAtGroup = pendingEmptyAtGroup,
                    ),
                )
            }
        }
        val plan = SwitchWindowPlan(kind, frozen.handoffThrough)
        return object : SwitchCodec by AcpSwitchCodec {
            override fun canReuseContinuation(
                source: KodexAgentSettings,
                continuation: Continuation,
                target: KodexAgentSettings,
            ): Boolean = reusable && AcpSwitchCodec.canReuseContinuation(source, continuation, target)

            override fun preparedPlanOrNull(): SwitchWindowPlan = plan
        }
    }

    override fun replacement(
        window: List<AgentCommit>,
        through: HistoryPosition,
        target: KodexAgentSettings,
        retainedItems: List<CompactionRetainedItem>,
    ): CompactionPoint = pureHandoffCheckpoint(through, retainedItems)

    override fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: Continuation,
        target: KodexAgentSettings,
    ): Boolean {
        val sourceRunner = source.runner as? AgentRunnerSettings.Acp ?: return false
        val targetRunner = target.runner as? AgentRunnerSettings.Acp ?: return false
        val sourceConfig = sourceRunner.providerConfig.value
        val targetConfig = targetRunner.providerConfig.value
        return continuation is Continuation.Acp &&
            continuation.clientConfigId == sourceConfig.clientConfigId &&
            continuation.clientConfigId == targetConfig.clientConfigId &&
            continuation.cwd == source.cwd &&
            continuation.cwd == target.cwd &&
            sourceRunner.recoverableOptions().keys == targetRunner.recoverableOptions().keys
    }

    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = window.isEmpty()

    internal fun summaryCheckpoint(
        window: List<AgentCommit>,
        retained: List<CompactionRetainedItem> = emptyList(),
    ): CompactionPoint.Summary {
        val lines = transcriptItems(window, retained).asSequence().flatMap(::renderPlaintextLines).filter { it.isNotBlank() }.toList()
        val separator = "\n\n"
        val selected = boundedTranscript(lines, ManualSummaryCharBudget, separator.length)
        return CompactionPoint.Summary(
            summary = selected.joinToString(separator) { (line, length) ->
                if (length == line.length) line else "${line.take(length - 1)}…"
            },
            retainedItems = retained,
        )
    }

    internal fun transcriptItems(
        window: List<AgentCommit>,
        retained: List<CompactionRetainedItem>,
    ): List<AgentCommit> {
        val remaining = retained.groupingBy { it.checkpointItem() }.eachCount().toMutableMap()
        fun consumeRetained(item: CompactionRetainedItem): Boolean {
            val key = item.checkpointItem()
            val count = remaining[key] ?: return false
            if (count == 1) remaining.remove(key) else remaining[key] = count - 1
            return true
        }
        fun retainedElsewhere(item: AgentCommit): Boolean =
            item is CompactionRetainedItem && consumeRetained(item)
        return window.asReversed().asSequence()
            .flatMap { commit ->
                when {
                    retainedElsewhere(commit) -> emptySequence()
                    commit is CompactionPoint -> {
                        val previous = when (commit) {
                            is CompactionPoint.Repaired, is CompactionPoint.Pruned ->
                                commit.collectRetainedItems().filterIsInstance<IndexEvent.NoSteer.SubagentCreated>()
                            else -> commit.retainedItems
                        }
                        val items = previous.asReversed().asSequence()
                            .filterNot(::consumeRetained)
                            .filterIsInstance<AgentCommit>()
                        if (commit is CompactionPoint.Summary) sequenceOf(commit) + items else items
                    }
                    else -> sequenceOf(commit)
                }
            }
            .toList().asReversed()
    }

    internal data class AskPayload(val answers: String, val questions: String)

    internal fun askPayload(event: StableAskUserEvent) = AskPayload(
        OpenAiJsonCodec.encodeToString(RequestUserInputResponse.serializer(), event.response),
        OpenAiJsonCodec.encodeToString(RequestUserInputArgs.serializer(), event.arguments),
    )

    internal fun renderPlaintextLines(commit: AgentCommit): Sequence<String> = when (commit) {
        is CompactionPoint.Summary -> sequenceOf(commit.summary)
        is StableUserMessage -> sequenceOf("User: ${commit.content.plaintextOnly()}")
        is AssistantMessage -> {
            val role = if (commit.phase == MessagePhase.Commentary) "Assistant commentary" else "Assistant"
            sequenceOf("$role: ${commit.content.plaintextOnly()}")
        }
        is IndexEvent.NoSteer.LegacyDeveloperMessage -> sequenceOf("Developer: ${commit.content.plaintextOnly()}")
        is StableAgentMessage -> sequenceOf(
            "Agent ${commit.author} to ${commit.recipient}: " +
                commit.content.filterIsInstance<AgentMessageInputContent.InputText>().joinToString("\n") { it.text },
        )
        is StableAskUserEvent -> {
            val (answers, questions) = askPayload(commit)
            sequenceOf("ask_user #${commit.askId} answered.\nanswers: $answers\nquestions: $questions")
        }
        is AgentCommit.Steerable -> formatSteerAsPromptParts(listOf(commit)).asSequence()
            .filterIsInstance<AcpPromptPart.Text>().map { it.text }
        is IndexEvent.NoSteer.SubagentCreated -> sequenceOf(commit.notice)
        is StableAcpToolCall -> sequenceOf("Remote tool [${commit.status}]: ${commit.title}")
        else -> emptySequence()
    }

    internal fun boundedTranscript(lines: List<String>, budget: Int, separatorLength: Int): List<Pair<String, Int>> {
        val selected = ArrayDeque<Pair<String, Int>>()
        var remaining = budget
        for (line in lines.asReversed()) {
            val available = remaining - if (selected.isEmpty()) 0 else separatorLength
            if (available <= 1) break
            val length = minOf(line.length, available)
            selected.addFirst(line to length)
            remaining = available - length
        }
        return selected
    }
}

private fun List<ContentItem>.plaintextOnly(): String =
    mapNotNull {
        when (it) {
            is ContentItem.InputText -> it.text
            is ContentItem.OutputText -> it.text
            is ContentItem.InputImage -> null
        }
    }.joinToString("\n")
