package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstate.contract.AcpRemoteSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ToolIntentTitle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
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
import io.github.stream29.kodex.provider.llm.FrozenSwitchWindow
import io.github.stream29.kodex.provider.llm.SwitchCodec
import io.github.stream29.kodex.provider.llm.SwitchProgressability
import io.github.stream29.kodex.provider.llm.SwitchWindowKind
import io.github.stream29.kodex.provider.llm.SwitchWindowPlan
import io.github.stream29.kodex.provider.llm.checkpointItem
import io.github.stream29.kodex.provider.llm.collectRetainedItems
import io.github.stream29.kodex.provider.llm.commitRetainedView
import io.github.stream29.kodex.provider.llm.samplingEvidence
import io.github.stream29.kodex.provider.llm.selectCompactionPrefix
import io.github.stream29.kodex.provider.llm.splitCompaction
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

internal fun CompactionRetainedItem.isLegacyAcpLeaf(): Boolean =
    this is StableUserMessage || this is StableAskUserEvent || this is StableScheduleEvent ||
        this is IndexEvent.NoSteer.ProgressNote || this is IndexEvent.NoSteer.SubagentCreated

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
    val expanded = reduction.expanded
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
        } else {
            for (line in AcpSwitchCodec.renderPlaintextLines(commit)) {
                if (line.isNotBlank()) add(AcpPromptPart.Text(line))
            }
        }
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
 * Pure R6 C3 planner for manual/auto ACP compaction on a single [AcpWindowReduction].
 * Blocks lossy cuts when sampling evidence blocks compaction, no positive coordinate/prefix exists,
 * active work is uncertain/pending, or legacy encoding (`writeWindowState == false`) cannot
 * preserve the active suffix without loss.
 */
internal fun planAcpCompaction(
    reduction: AcpWindowReduction,
    headIndex: Long,
    acpState: CompactionAcpState? = null,
    writeWindowState: Boolean = false,
    commandId: String? = null,
    allowUnclosedInbound: Boolean = false,
): AcpCompactionPlan {
    check(headIndex > 0L) { "ACP compaction requires a positive commit coordinate (got $headIndex)." }
    check(!reduction.window.samplingEvidence().blocksCompaction) {
        "Cannot compact ACP window while unconfirmed dispatches or active retries remain."
    }
    val expanded = reduction.expanded
    check(expanded?.ambiguous != true) { "Cannot compact an ambiguous ACP compaction checkpoint." }
    check(!reduction.activeWorkUncertain && !reduction.activeWorkDispatchPending) {
        "Cannot compact ACP window while checkpoint active work delivery is unconfirmed."
    }
    val activeFromCheckpoint = expanded?.active.orEmpty()
    val activeCount = activeFromCheckpoint.size
    val suffixWorkRows = reduction.window.suffix.filter { it.commit.isAcpCompactionWorkCommit() }
    val work = activeFromCheckpoint + suffixWorkRows.map { it.commit }
    val groups = expanded?.windowState?.groups.orEmpty()
    var firstProtected = work.size
    if (!reduction.activeWorkClosed && activeCount > 0) firstProtected = 0
    if (!allowUnclosedInbound) {
        for ((offset, row) in suffixWorkRows.withIndex()) {
            val workIndex = activeCount + offset
            if (row.commit.isAcpInboundType() && comparePositions(row.position, reduction.watermark) > 0) {
                firstProtected = minOf(firstProtected, workIndex)
            }
        }
    }
    val split = splitCompaction(work, firstProtected, groups)
    val oldP = expanded?.history.orEmpty()
    if (split.closed.isEmpty() && oldP.isEmpty()) {
        throw IllegalStateException("No compressible prefix available for ACP compaction.")
    }
    if (split.closed.isEmpty() && split.active.isNotEmpty()) {
        throw IllegalStateException("Cannot compact ACP window: all work items remain active.")
    }
    if (!writeWindowState && split.active.isNotEmpty()) {
        throw IllegalStateException(
            "Cannot write legacy ACP compaction while active suffix items remain (window_state writing is disabled).",
        )
    }
    val lastInboundInClosed = split.closed.indexOfLast { it is StableUserMessage }.takeIf { it >= 0 }
    val hasInboundInActive = split.active.any { it is StableUserMessage }
    val latestInbound = when {
        hasInboundInActive -> split.closed.size
        lastInboundInClosed != null -> lastInboundInClosed
        else -> null
    }
    val oldAnchor = expanded?.windowState?.anchor?.takeIf { it < oldP.size }
    val selected = selectCompactionPrefix(
        oldP = oldP,
        oldAnchor = oldAnchor,
        closed = split.closed,
        latestInbound = latestInbound,
    )
    val retainedForWrite = if (writeWindowState) {
        selected.retainedItems
    } else {
        selected.retainedItems.filter { it.isLegacyAcpLeaf() }
    }
    val windowForSummary = buildList<AgentCommit> {
        reduction.checkpoint?.commit?.let { add(it) }
        addAll(split.closed)
    }
    val summary = AcpSwitchCodec.summaryCheckpoint(windowForSummary, retainedForWrite)
    val windowState = if (writeWindowState) {
        val anchor = selected.anchor
        CompactionWindowState(
            v = 1,
            anchor = anchor,
            groups = split.groups,
            acp = acpState,
        )
    } else null
    val checkpoint: CompactionPoint = if (split.active.isEmpty()) {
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
            items = listOf(inner) + split.active,
            windowState = windowState,
        )
    }
    return AcpCompactionPlan(
        checkpoint = checkpoint,
        headIndex = headIndex,
        hasActiveSuffix = split.active.isNotEmpty(),
        acpState = acpState,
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
    val reduction = reduceAcpWindow(window, head)
    return planAcpCompaction(
        reduction = reduction,
        headIndex = head,
        writeWindowState = false,
        allowUnclosedInbound = allowUnclosedInbound,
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
    ): SwitchCodec {
        val blocksCompaction = frozen.window.samplingEvidence().blocksCompaction
        val continuation = frozen.continuation?.cursor
        val reusable = frozen.settled.isEmpty() &&
            continuation != null &&
            canReuseContinuation(source, continuation, target)
        val plan = if (reusable) {
            SwitchWindowPlan(
                kind = SwitchWindowKind.ReuseContinuation,
                boundary = frozen.handoffThrough,
                progressability = if (blocksCompaction) {
                    SwitchProgressability.Unknown("Unconfirmed dispatch or active retry present; reusing matching ACP binding without checkpoint.")
                } else {
                    SwitchProgressability.Progressable("Matching ACP binding and recoverable option key set.")
                },
            )
        } else {
            SwitchWindowPlan(
                kind = SwitchWindowKind.ReplayWindow,
                boundary = frozen.handoffThrough,
                progressability = if (blocksCompaction) {
                    SwitchProgressability.Blocked("Unconfirmed dispatch or active retry blocks compaction; switching configuration without checkpoint.")
                } else {
                    SwitchProgressability.Unknown("Cold start will reduce the latest window without writing a checkpoint.")
                },
            )
        }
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
    ): CompactionPoint? = null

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

    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = false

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
