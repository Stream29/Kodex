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
import io.github.stream29.kodex.provider.llm.containsPrivateContent
import io.github.stream29.kodex.provider.llm.isPrivateBindingCompatible
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef

internal enum class ReconfigureReceiptOutcome {
    Confirmed,
    Conflict,
    Malformed,
}

internal data class ReconfigureReceipt(
    val source: IndexedAgentCommit,
    val group: List<AgentCommit>,
    val change: ConfirmedChange?, // Null for verified Unchanged/Rejected decisions, conflicts, and malformed groups.
    val decision: SwitchDecision? = null, // Null for legacy no-decision sources, conflicts, and malformed groups.
    val outcome: ReconfigureReceiptOutcome = ReconfigureReceiptOutcome.Confirmed,
    val diagnostic: String? = null,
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
        expectedPausedThrough: Long? = target.pausedThrough,
    ): Boolean {
        val base = if (!compacted) target else target.copy(
            windowNumber = target.windowNumber + 1, previousWindowId = target.windowId, windowId = applied.windowId,
        )
        // Canonical session names live on agents.name; persisted Snapshot.LlmSettings strips "name" on write.
        // Normalize name on both sides so historical snapshots carrying a legacy non-empty name still confirm.
        return applied.copy(name = "") == base.copy(
            name = "",
            privateInvalidThrough = expectedPrivateInvalidThrough,
            pausedThrough = expectedPausedThrough,
        )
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
    if (index > head.headIndex) {
        return malformedReceipt(source, emptyList(), "Switch source index $index exceeds head ${head.headIndex}.")
    }
    val rows = getCommitsIn(index..index, expectedRevertClock = revertClock)
    val group = rows.map { it.commit }
    if (rows.isEmpty() || rows.indices.any { rows[it].commitIndex != index || rows[it].partIndex != it } ||
        rows.getOrNull(source.partIndex)?.commit != source.commit
    ) {
        return malformedReceipt(source, group, "Inconsistent switch source at ${source.position}.")
    }
    val before = index - 1
    return when (val commit = source.commit) {
        is ArchivedLog.SwitchEvidence -> confirmDecisionOnly(command, revertClock, source, group, commit, before)
        is KodexAgentSettings -> confirmChange(command, revertClock, source, group, admitted, commit, before)
        else -> conflictReceipt(source, group)
    }
}

private fun malformedReceipt(
    source: IndexedAgentCommit,
    group: List<AgentCommit>,
    diagnostic: String,
): ReconfigureReceipt = ReconfigureReceipt(
    source = source,
    group = group,
    change = null,
    decision = null,
    outcome = ReconfigureReceiptOutcome.Malformed,
    diagnostic = diagnostic,
)

private fun conflictReceipt(
    source: IndexedAgentCommit,
    group: List<AgentCommit>,
): ReconfigureReceipt = ReconfigureReceipt(
    source = source,
    group = group,
    change = null,
    decision = null,
    outcome = ReconfigureReceiptOutcome.Conflict,
)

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
): ReconfigureReceipt {
    if (source.partIndex != 0 || group.size != 1) {
        return malformedReceipt(source, group, "Standalone switch decision must be a single-part group at part 0.")
    }
    val decision = evidence.switchDecisionOrNull()
        ?: return malformedReceipt(source, group, "SwitchEvidence failed schema validation.")
    if (decision.status != SwitchDecisionStatus.Unchanged && decision.status != SwitchDecisionStatus.Rejected) {
        return malformedReceipt(source, group, "Standalone switch decision has unexpected status ${decision.status}.")
    }
    val owner = agentId
        ?: return malformedReceipt(source, group, "Storage is missing agentId for switch decision validation.")
    if (decision.agentId != owner || decision.revertClock != revertClock || decision.commandId != command.commandId) {
        return malformedReceipt(source, group, "Switch decision metadata does not match source owner, clock, or commandId.")
    }
    if (!decision.matches(owner, revertClock, command)) {
        return conflictReceipt(source, group)
    }
    val previousRow = previousSettingsRow(before, revertClock)
    if (previousRow != null && previousRow.commit !is KodexAgentSettings) {
        return malformedReceipt(source, group, "Previous settings row before switch decision is not KodexAgentSettings.")
    }
    val expectedSettingsIndex = previousRow?.commitIndex ?: 0L
    if (decision.settingsIndex != expectedSettingsIndex) {
        return malformedReceipt(
            source,
            group,
            "Switch decision settingsIndex ${decision.settingsIndex} does not match expected $expectedSettingsIndex.",
        )
    }
    return ReconfigureReceipt(source, group, change = null, decision = decision, outcome = ReconfigureReceiptOutcome.Confirmed)
}

private suspend fun KodexAgentStorage.confirmChange(
    command: TurnControl.ReconfigureExecution,
    revertClock: RevertClock,
    source: IndexedAgentCommit,
    group: List<AgentCommit>,
    admitted: KodexAgentSettings?,
    applied: KodexAgentSettings,
    before: Long,
): ReconfigureReceipt {
    if (before == 0L) {
        return malformedReceipt(source, group, "Settings switch source has no preceding commit.")
    }
    val evidences = group.withIndex().filter { it.value is ArchivedLog.SwitchEvidence }
    val decision = if (evidences.isEmpty()) {
        null
    } else {
        val evidenceEntry = evidences.singleOrNull()
            ?: return malformedReceipt(source, group, "Settings switch group contains ${evidences.size} SwitchEvidence parts.")
        if (evidenceEntry.index != source.partIndex + 1) {
            return malformedReceipt(source, group, "SwitchEvidence must immediately follow settings part.")
        }
        val parsed = (evidenceEntry.value as ArchivedLog.SwitchEvidence).switchDecisionOrNull()
            ?: return malformedReceipt(source, group, "SwitchEvidence in settings switch group failed schema validation.")
        if (parsed.status != SwitchDecisionStatus.Applied) {
            return malformedReceipt(source, group, "SwitchEvidence in settings switch group has unexpected status ${parsed.status}.")
        }
        val owner = agentId
            ?: return malformedReceipt(source, group, "Storage is missing agentId for switch group validation.")
        if (parsed.agentId != owner || parsed.revertClock != revertClock || parsed.commandId != command.commandId) {
            return malformedReceipt(source, group, "SwitchEvidence metadata does not match source owner, clock, or commandId.")
        }
        if (!parsed.matches(owner, revertClock, command)) {
            return conflictReceipt(source, group)
        }
        parsed
    }
    val previousRow = previousSettingsRow(before, revertClock)
        ?: return malformedReceipt(source, group, "Missing previous settings before switch source.")
    val previous = previousRow.commit as? KodexAgentSettings
        ?: return malformedReceipt(source, group, "Previous settings row before switch source is not KodexAgentSettings.")
    if (decision != null && decision.settingsIndex != previousRow.commitIndex) {
        return malformedReceipt(
            source,
            group,
            "Applied SwitchDecision settingsIndex ${decision.settingsIndex} does not match previous settings ${previousRow.commitIndex}.",
        )
    }
    val pending = (getEffectivePendingCommitAt(before, revertClock)?.commit as? Snapshot.PendingTools)?.items.orEmpty()
    val disable = mutableListOf<ScriptRunRef>()
    var part = 0
    if (pending.isNotEmpty()) {
        if (group.getOrNull(part++) != Snapshot.PendingTools(emptyList())) {
            return malformedReceipt(source, group, "Switch group with pending tools is missing PendingTools clearing snapshot.")
        }
        for (record in pending) {
            val item = group.getOrNull(part++)
            when (record) {
                is PendingAwait -> if (item !is StableAwait || item.callId != record.callId || item.itemId != record.itemId ||
                    item.arguments != record.arguments || item.result !is StableAwaitEventResult.Output
                ) return malformedReceipt(source, group, "Switch group failed PendingAwait settlement validation.")
                is PendingSpawnTerminalAwait -> {
                    if (item !is StableSpawnTerminal || item.callId != record.callId || item.itemId != record.itemId ||
                        item.arguments != record.arguments
                    ) return malformedReceipt(source, group, "Switch group failed PendingSpawnTerminalAwait settlement validation.")
                    val output = (item.result as? StableSpawnTerminalResult.Output)?.value
                    if (!record.arguments.notifyOnExit && !output.isFinalExit) disable += record.terminalId
                }
                else -> return malformedReceipt(source, group, "Switch group cannot settle non-await pending record.")
            }
        }
    }
    if (source.partIndex != part++) {
        return malformedReceipt(source, group, "Settings source part index ${source.partIndex} does not match expected ${part - 1}.")
    }
    if (decision != null) part++
    val compaction = group.getOrNull(part) as? CompactionPoint
    val compacted = compaction != null
    if (compacted) {
        if (applied.windowId.isBlank() || applied.windowId == previous.windowId) {
            return malformedReceipt(source, group, "Compacted switch group did not advance to a valid windowId.")
        }
        part++
    }
    val cursor = latestActiveContinuationWithIndex(revertClock.value, before)?.cursor
    val invalid = group.getOrNull(part) as? Continuation.Invalid
    if (invalid != null) {
        if (cursor == null || invalid != Continuation.Invalid(SwitchLlmInvalidationReason,
                (cursor as? Continuation.Acp)?.lastDispatchedCommitIndex)
        ) return malformedReceipt(source, group, "Switch group contains an invalid Continuation.Invalid part.")
        part++
    }
    val reused = cursor != null && invalid == null
    if (reused && (compacted || cursor is Continuation.Acp && pending.isNotEmpty())) {
        return malformedReceipt(source, group, "Switch group illegally reused continuation across compaction or ACP pending settlement.")
    }
    val resumeCommit = group.getOrNull(part) as? Resume
    when (command.resume) {
        true -> {
            if (resumeCommit == null) {
                return malformedReceipt(source, group, "Switch group is missing required Resume commit.")
            }
            part++
        }
        false -> {
            if (resumeCommit != null) {
                return malformedReceipt(source, group, "Switch group unexpectedly emitted Resume when resume=false.")
            }
        }
        null -> if (resumeCommit != null) part++
    }
    if (!matchesSwitchGroup(before, revertClock, cursor, group.subList(0, part), group)) {
        return malformedReceipt(source, group, "Switch group parts do not match expected switch layout.")
    }
    val allowedPausedThrough = setOf(previous.pausedThrough, source.commitIndex, null)
    if (applied.pausedThrough !in allowedPausedThrough) {
        return malformedReceipt(
            source,
            group,
            "Unexpected pausedThrough ${applied.pausedThrough}; allowed=$allowedPausedThrough.",
        )
    }

    val prevBound = previous.privateInvalidThrough
    val bindingCompatible = isPrivateBindingCompatible(previous, applied)
    val allowedInvalidThrough: Set<HistoryPosition?> = if (bindingCompatible) {
        setOf(prevBound)
    } else {
        if (compaction?.containsPrivateContent() == true) {
            return malformedReceipt(source, group, "Cross-binding switch checkpoint cannot carry private content.")
        }
        val window = modelWindowAt(TimelineHead(revertClock, before), setOf(CommitType.WorkReasoning))
        val hasUnmaskedPrivate = window.checkpoint?.let {
            (prevBound == null || it.position > prevBound) && it.commit.containsPrivateContent()
        } == true || window.suffix.any { row ->
            (prevBound == null || row.position > prevBound) && row.commit.containsPrivateContent()
        }
        if (!hasUnmaskedPrivate) {
            setOf(prevBound)
        } else {
            val handoffThrough = if (pending.isEmpty()) {
                readCommitParts(
                    TimelineHead(revertClock, before),
                    CommitType.entries.toSet(),
                    afterExclusive = window.checkpoint?.position,
                    limit = 1,
                    direction = CommitGroupPageDirection.Last,
                ).singleOrNull()?.position ?: window.checkpoint?.position
                    ?: return malformedReceipt(source, group, "Missing handoff position for cross-binding switch.")
            } else {
                HistoryPosition(source.commitIndex, pending.size)
            }
            val advancedInvalidThrough = if (prevBound != null && prevBound >= handoffThrough) prevBound else handoffThrough
            // Historical writeNewFormat=false kept prevBound (including null) on non-private replacement checkpoints.
            if (compaction != null) {
                setOf(prevBound, advancedInvalidThrough)
            } else {
                setOf(advancedInvalidThrough)
            }
        }
    }
    if (applied.privateInvalidThrough !in allowedInvalidThrough) {
        return malformedReceipt(
            source,
            group,
            "Unexpected privateInvalidThrough ${applied.privateInvalidThrough}; allowed=$allowedInvalidThrough.",
        )
    }

    val change = ConfirmedChange(previous, applied, compacted, reused, disable)
    if (admitted != null) {
        return if (admitted == applied || change.matches(admitted, applied.privateInvalidThrough, applied.pausedThrough)) {
            ReconfigureReceipt(source, group, change = change, decision = decision, outcome = ReconfigureReceiptOutcome.Confirmed)
        } else {
            malformedReceipt(source, group, "Switch settings do not match admitted target.")
        }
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
        return malformedReceipt(source, group, "Historical execution admission rejected the recorded switch.")
    }
    val legacyUpgrade = (previous.runner as? AgentRunnerSettings.Responses)?.providerConfig is Recorded.Legacy &&
        (applied.runner as? AgentRunnerSettings.Responses)?.providerConfig is Recorded.Current
    val resumeStateChanged = applied.pausedThrough != previous.pausedThrough || resumeCommit != null
    return if ((!target.unchanged || legacyUpgrade || resumeStateChanged) &&
        change.matches(target.settings, applied.privateInvalidThrough, applied.pausedThrough)
    ) {
        ReconfigureReceipt(source, group, change = change, decision = decision, outcome = ReconfigureReceiptOutcome.Confirmed)
    } else {
        malformedReceipt(source, group, "Recorded switch settings do not match historical admission target.")
    }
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
