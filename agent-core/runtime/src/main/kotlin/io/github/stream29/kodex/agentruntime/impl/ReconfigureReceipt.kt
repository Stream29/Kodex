package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.matchesSwitchGroup
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentturn.contract.SwitchDecision
import io.github.stream29.kodex.agentturn.contract.SwitchDecisionStatus
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.matches
import io.github.stream29.kodex.agentturn.contract.switchDecisionOrNull
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.normalizeEffort
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef

internal data class ReconfigureReceipt(
    val source: IndexedAgentCommit,
    val group: List<AgentCommit>,
    val change: ConfirmedChange?, // Null for verified Unchanged/Rejected decisions and conflicts.
    val decision: SwitchDecision? = null, // Null for legacy no-decision sources and conflicts/incomplete groups.
)

internal data class ConfirmedChange(
    val previous: KodexAgentSettings,
    val applied: KodexAgentSettings,
    val compacted: Boolean,
    val reused: Boolean,
    val disable: List<ScriptRunRef>,
) {
    fun matches(
        target: KodexAgentSettings,
        expectedPrivateInvalidThrough: HistoryPosition? = target.privateInvalidThrough,
    ): Boolean {
        val base = if (!compacted) target else target.copy(
            windowNumber = target.windowNumber + 1, previousWindowId = target.windowId, windowId = applied.windowId,
        )
        return applied == base.copy(privateInvalidThrough = expectedPrivateInvalidThrough)
    }
}

internal suspend fun KodexAgentStorage.reconfigureReceipt(
    command: TurnControl.ReconfigureExecution,
    revertClock: RevertClock,
    admitted: KodexAgentSettings? = null,
): ReconfigureReceipt? {
    val head = currentHead()
    if (head.revertClock != revertClock) throw RevertClockMismatchException(revertClock, head.revertClock)
    val source = findSourceRow("control:${command.commandId}", head) ?: return null
    val index = source.commitIndex
    check(index <= head.headIndex)
    val rows = getCommitsIn(index..index, expectedRevertClock = revertClock)
    check(rows.isNotEmpty() && rows.indices.all { rows[it].commitIndex == index && rows[it].partIndex == it })
    check(rows.getOrNull(source.partIndex)?.commit == source.commit) { "Inconsistent switch source at ${source.position}" }
    val group = rows.map { it.commit }
    val before = index - 1
    return when (val commit = source.commit) {
        is ArchivedLog.SwitchEvidence -> ReconfigureReceipt(
            source,
            group,
            change = null,
            decision = confirmDecisionOnly(command, revertClock, source, group, commit, before),
        )
        is KodexAgentSettings -> {
            val confirmed = confirmChange(command, revertClock, source, group, admitted, commit, before)
            ReconfigureReceipt(source, group, change = confirmed?.first, decision = confirmed?.second)
        }
        else -> ReconfigureReceipt(source, group, change = null, decision = null)
    }
}

private suspend fun KodexAgentStorage.previousSettingsRow(
    before: Long,
    revertClock: RevertClock,
): IndexedAgentCommit? = if (before > 0L) {
    getLastCommitsIn(1L..before, setOf(CommitType.SnapshotLlmSettings), 1, revertClock).lastOrNull()
} else {
    null
}

private suspend fun KodexAgentStorage.confirmDecisionOnly(
    command: TurnControl.ReconfigureExecution,
    revertClock: RevertClock,
    source: IndexedAgentCommit,
    group: List<AgentCommit>,
    evidence: ArchivedLog.SwitchEvidence,
    before: Long,
): SwitchDecision? {
    if (source.partIndex != 0 || group.size != 1) return null
    val decision = evidence.switchDecisionOrNull() ?: return null
    if (decision.status != SwitchDecisionStatus.Unchanged && decision.status != SwitchDecisionStatus.Rejected) {
        return null
    }
    val owner = agentId ?: return null
    if (!decision.matches(owner, revertClock, command)) return null
    val previousRow = previousSettingsRow(before, revertClock)
    if (previousRow != null && previousRow.commit !is KodexAgentSettings) return null
    val expectedSettingsIndex = previousRow?.commitIndex ?: 0L
    return decision.takeIf { it.settingsIndex == expectedSettingsIndex }
}

private suspend fun KodexAgentStorage.confirmChange(
    command: TurnControl.ReconfigureExecution,
    revertClock: RevertClock,
    source: IndexedAgentCommit,
    group: List<AgentCommit>,
    admitted: KodexAgentSettings?,
    applied: KodexAgentSettings,
    before: Long,
): Pair<ConfirmedChange, SwitchDecision?>? {
    if (before == 0L) return null
    val evidences = group.withIndex().filter { it.value is ArchivedLog.SwitchEvidence }
    val decision = if (evidences.isEmpty()) {
        null
    } else {
        val evidenceEntry = evidences.singleOrNull() ?: return null
        if (evidenceEntry.index != source.partIndex + 1) return null
        val parsed = (evidenceEntry.value as ArchivedLog.SwitchEvidence).switchDecisionOrNull() ?: return null
        if (parsed.status != SwitchDecisionStatus.Applied) return null
        val owner = agentId ?: return null
        if (!parsed.matches(owner, revertClock, command)) return null
        parsed
    }
    val previousRow = previousSettingsRow(before, revertClock) ?: return null
    val previous = previousRow.commit as? KodexAgentSettings ?: return null
    if (decision != null && decision.settingsIndex != previousRow.commitIndex) return null
    val pending = (getEffectivePendingCommitAt(before, revertClock)?.commit as? Snapshot.PendingTools)?.items.orEmpty()
    val disable = mutableListOf<ScriptRunRef>()
    var part = 0
    if (pending.isNotEmpty()) {
        if (group.getOrNull(part++) != Snapshot.PendingTools(emptyList())) return null
        for (record in pending) {
            val item = group.getOrNull(part++)
            when (record) {
                is PendingAwait -> if (item !is StableAwait || item.callId != record.callId || item.itemId != record.itemId ||
                    item.arguments != record.arguments || item.result !is StableAwaitEventResult.Output) return null
                is PendingSpawnTerminalAwait -> {
                    if (item !is StableSpawnTerminal || item.callId != record.callId || item.itemId != record.itemId ||
                        item.arguments != record.arguments) return null
                    val output = (item.result as? StableSpawnTerminalResult.Output)?.value
                    if (!record.arguments.notifyOnExit && !output.isFinalExit) disable += record.terminalId
                }
                else -> return null
            }
        }
    }
    if (source.partIndex != part++) return null
    if (decision != null) part++
    val compaction = group.getOrNull(part) as? CompactionPoint
    val compacted = compaction != null
    if (compacted) {
        if (applied.windowId.isBlank() || applied.windowId == previous.windowId) return null
        part++
    }
    val cursor = latestActiveContinuationWithIndex(revertClock.value, before)?.cursor
    val invalid = group.getOrNull(part) as? Continuation.Invalid
    if (invalid != null) {
        if (cursor == null || invalid != Continuation.Invalid(SwitchLlmInvalidationReason,
                (cursor as? Continuation.Acp)?.lastDispatchedCommitIndex)) return null
        part++
    }
    val reused = cursor != null && invalid == null
    if (reused && (compacted || cursor is Continuation.Acp && pending.isNotEmpty())) return null
    if (command.resume && group.getOrNull(part++) != Resume()) return null
    if (!matchesSwitchGroup(before, revertClock, cursor, group.subList(0, part), group)) return null

    val prevBound = previous.privateInvalidThrough
    val bindingCompatible = privateBindingCompatible(previous, applied)
    val expectedInvalidThrough = if (bindingCompatible) {
        prevBound
    } else {
        if (compaction?.containsPrivateContent() == true) {
            return null
        }
        val window = modelWindowAt(TimelineHead(revertClock, before), setOf(CommitType.WorkReasoning))
        val hasUnmaskedPrivate = window.checkpoint?.let {
            (prevBound == null || it.position > prevBound) && it.commit.containsPrivateContent()
        } == true || window.suffix.any { row ->
            (prevBound == null || row.position > prevBound) && row.commit.containsPrivateContent()
        }
        if (!hasUnmaskedPrivate) {
            prevBound
        } else {
            val handoffThrough = if (pending.isEmpty()) {
                readCommitParts(
                    TimelineHead(revertClock, before),
                    CommitType.entries.toSet(),
                    afterExclusive = window.checkpoint?.position,
                    limit = 1,
                    direction = CommitGroupPageDirection.Last,
                ).singleOrNull()?.position ?: window.checkpoint?.position ?: return null
            } else {
                HistoryPosition(source.commitIndex, pending.size)
            }
            if (prevBound != null && prevBound >= handoffThrough) prevBound else handoffThrough
        }
    }
    if (applied.privateInvalidThrough != expectedInvalidThrough) return null

    val change = ConfirmedChange(previous, applied, compacted, reused, disable)
    if (admitted != null) {
        return (change to decision).takeIf { admitted == applied || change.matches(admitted, expectedInvalidThrough) }
    }

    // Replay only the pure admission rules. Defaults selected at execution belong to history, not today's catalog.
    val historical = ExecutionAdmission(
        resolveResponses = { recorded ->
            when (recorded) {
                is Recorded.Current -> recorded.value
                is Recorded.Legacy -> ((applied.runner as? AgentRunnerSettings.Responses)?.providerConfig as? Recorded.Current)
                    ?.value
                    ?.takeIf { recorded.value.matchesRecorded(it) }
            }
        },
        resolveGemini = { it },
        acpDefaultModel = { _, _ -> (applied.runner as? AgentRunnerSettings.Acp)?.frozenDefaultModel },
        // Only a changed workspace passed through the daemon. Replay its recorded
        // canonical path, not today's symlink target. Keep the requested environment.
        guardDirectory = { _, requested -> requested.copy(path = applied.cwd.path) to {} },
    )
    val target = try {
        historical.resolve(previous, command.intent)
    } catch (_: RejectedControl) {
        return null
    }
    return (change to decision).takeIf {
        !target.unchanged && change.matches(target.settings, expectedInvalidThrough)
    }
}

private fun privateBindingCompatible(
    source: KodexAgentSettings,
    target: KodexAgentSettings,
): Boolean {
    val sourceConfig = ((source.runner as? AgentRunnerSettings.Responses)?.providerConfig as? Recorded.Current)?.value
    val targetConfig = ((target.runner as? AgentRunnerSettings.Responses)?.providerConfig as? Recorded.Current)?.value
    return sourceConfig is LlmConfig.Codex &&
        targetConfig is LlmConfig.Codex &&
        sourceConfig.providerId == targetConfig.providerId &&
        sourceConfig.model == targetConfig.model &&
        source.cwd == target.cwd
}

private fun AgentCommit.containsPrivateContent(): Boolean = when (this) {
    is CompactionPoint.Native -> true
    is CompactionPoint.Pruned -> items.any { it.containsPrivateContent() }
    is CompactionPoint.Repaired -> items.any { it.containsPrivateContent() }
    is StableReasoning -> !item.encryptedContent.isNullOrEmpty()
    else -> false
}

private fun FixedLegacyResponses.matchesRecorded(selected: LlmConfig.Responses): Boolean =
    selected.providerId == providerId &&
        selected.model == model &&
        (effort == selected.effort ||
            (selected is LlmConfig.Codex && effort.matchesStoredAlias(selected.effort))) &&
        tier == (selected as? LlmConfig.Codex)?.tier

// The settings row does not store the protocol. A legacy Codex spelling can only have
// been admitted if its normalization produced the recorded, known effort.
private fun ReasoningEffort.matchesStoredAlias(stored: ReasoningEffort): Boolean =
    this !is ReasoningEffort.Known && stored is ReasoningEffort.Known &&
        (OpenAiResponsesProtocol.ChatGptOAuth.normalizeEffort(this) == stored ||
            OpenAiResponsesProtocol.CodexApi.normalizeEffort(this) == stored)
