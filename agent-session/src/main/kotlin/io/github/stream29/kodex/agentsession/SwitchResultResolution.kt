package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ArchivedLog
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SwitchLlmInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.matchesSwitchGroup
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getEffectivePendingCommitAt
import io.github.stream29.kodex.agentturn.contract.SwitchDecision
import io.github.stream29.kodex.agentturn.contract.SwitchDecisionStatus
import io.github.stream29.kodex.agentturn.contract.switchDecisionOrNull
import io.github.stream29.kodex.rpc.models.SwitchResult
import io.github.stream29.kodex.rpc.models.SwitchResultQuery
import io.github.stream29.kodex.rpc.models.SwitchResultStatus

/**
 * Resolves a durable `switchLlm` decision from the exact `control:<commandId>` source row,
 * its commit group, and bounded pre-group metadata without scanning older window commits.
 */
internal suspend fun KodexAgentStorage.resolveSwitchResult(
    agentId: AgentId,
    query: SwitchResultQuery,
    head: TimelineHead,
): SwitchResult {
    val unknown = unknownSwitchResult(query)
    if (head.headIndex == 0L || query.commandId.isBlank() || '\u0000' in query.commandId) {
        return unknown
    }
    val source = findSourceRow("control:${query.commandId}", head) ?: return unknown
    val index = source.commitIndex
    if (index > head.headIndex) return unknown
    val rows = getCommitsIn(index..index, expectedRevertClock = head.revertClock)
    if (rows.isEmpty() ||
        rows.indices.any { rows[it].commitIndex != index || rows[it].partIndex != it } ||
        rows.getOrNull(source.partIndex)?.commit != source.commit
    ) {
        return unknown
    }
    val group = rows.map { it.commit }
    return when (val commit = source.commit) {
        is KodexAgentSettings -> resolveAppliedSwitch(agentId, query, head, source, commit, group) ?: unknown
        is ArchivedLog.SwitchEvidence -> resolveEvidenceOnlySwitch(agentId, query, head, source, commit, group) ?: unknown
        else -> unknown
    }
}

internal fun unknownSwitchResult(query: SwitchResultQuery): SwitchResult = SwitchResult(
    commandId = query.commandId,
    revertClock = query.revertClock,
    status = SwitchResultStatus.Unknown,
)

private suspend fun KodexAgentStorage.resolveAppliedSwitch(
    agentId: AgentId,
    query: SwitchResultQuery,
    head: TimelineHead,
    source: IndexedAgentCommit,
    applied: KodexAgentSettings,
    group: List<AgentCommit>,
): SwitchResult? {
    val index = source.commitIndex
    val before = index - 1L
    val previousRow = lastSettingsBefore(index, head.revertClock) ?: return null
    val previous = previousRow.commit as? KodexAgentSettings ?: return null
    val pending = (getEffectivePendingCommitAt(before, head.revertClock)?.commit as? Snapshot.PendingTools)
        ?.items
        .orEmpty()
    if (!matchesPendingSettlement(pending, group, source.partIndex)) return null

    var part = source.partIndex + 1
    val evidence = group.getOrNull(part++) as? ArchivedLog.SwitchEvidence ?: return null
    val decision = decodeMatchingDecision(evidence, agentId, query) ?: return null
    if (decision.status != SwitchDecisionStatus.Applied) return null
    if (decision.settingsIndex != previousRow.commitIndex) return null

    val compacted = group.getOrNull(part) is CompactionPoint
    if (compacted) {
        if (applied.windowId.isBlank() ||
            applied.windowId == previous.windowId ||
            previous.windowNumber == Long.MAX_VALUE ||
            applied.windowNumber != previous.windowNumber + 1L ||
            applied.previousWindowId != previous.windowId
        ) {
            return null
        }
        part++
    } else if (
        applied.windowNumber != previous.windowNumber ||
        applied.windowId != previous.windowId ||
        applied.previousWindowId != previous.previousWindowId
    ) {
        return null
    }

    val cursor = latestActiveContinuationWithIndex(head.revertClock.value, before)?.cursor
    val invalid = group.getOrNull(part) as? Continuation.Invalid
    if (invalid != null) {
        val expectedInvalid = Continuation.Invalid(
            SwitchLlmInvalidationReason,
            (cursor as? Continuation.Acp)?.lastDispatchedCommitIndex,
        )
        if (cursor == null || invalid != expectedInvalid) return null
        part++
    }
    val reused = cursor != null && invalid == null
    if (reused && (compacted || (cursor is Continuation.Acp && pending.isNotEmpty()))) return null
    if (group.getOrNull(part) == Resume()) part++
    if (!matchesSwitchGroup(before, head.revertClock, cursor, group.subList(0, part), group)) return null

    return SwitchResult(
        commandId = query.commandId,
        revertClock = query.revertClock,
        status = SwitchResultStatus.Applied,
        settingsIndex = index,
        settings = applied,
        compacted = compacted,
        blocked = decision.blocked,
        rejectionCode = null,
    )
}

private suspend fun KodexAgentStorage.resolveEvidenceOnlySwitch(
    agentId: AgentId,
    query: SwitchResultQuery,
    head: TimelineHead,
    source: IndexedAgentCommit,
    evidence: ArchivedLog.SwitchEvidence,
    group: List<AgentCommit>,
): SwitchResult? {
    if (group.size != 1 || source.partIndex != 0) return null
    val decision = decodeMatchingDecision(evidence, agentId, query) ?: return null
    val previousRow = lastSettingsBefore(source.commitIndex, head.revertClock)
    if (previousRow != null && previousRow.commit !is KodexAgentSettings) return null
    return when (decision.status) {
        SwitchDecisionStatus.Applied -> null
        SwitchDecisionStatus.Unchanged -> {
            val existing = previousRow ?: return null
            if (decision.settingsIndex != existing.commitIndex) return null
            SwitchResult(
                commandId = query.commandId,
                revertClock = query.revertClock,
                status = SwitchResultStatus.Unchanged,
                settingsIndex = existing.commitIndex,
                settings = existing.commit as KodexAgentSettings,
                compacted = false,
                blocked = false,
                rejectionCode = null,
            )
        }
        SwitchDecisionStatus.Rejected -> {
            val expectedSettingsIndex = previousRow?.commitIndex ?: 0L
            if (decision.settingsIndex != expectedSettingsIndex) return null
            SwitchResult(
                commandId = query.commandId,
                revertClock = query.revertClock,
                status = SwitchResultStatus.Rejected,
                settingsIndex = null,
                settings = null,
                compacted = false,
                blocked = false,
                rejectionCode = decision.rejectionCode,
            )
        }
    }
}

private fun decodeMatchingDecision(
    evidence: ArchivedLog.SwitchEvidence,
    agentId: AgentId,
    query: SwitchResultQuery,
): SwitchDecision? {
    val decision = evidence.switchDecisionOrNull() ?: return null
    if (decision.agentId != agentId) return null
    if (decision.revertClock != query.revertClock) return null
    if (decision.commandId != query.commandId) return null
    return decision
}

private suspend fun KodexAgentStorage.lastSettingsBefore(
    index: Long,
    revertClock: RevertClock,
): IndexedAgentCommit? {
    val before = index - 1L
    if (before <= 0L) return null
    return getLastCommitsIn(1L..before, setOf(CommitType.SnapshotLlmSettings), 1, revertClock).lastOrNull()
}

private fun matchesPendingSettlement(
    pending: List<PendingRecord>,
    group: List<AgentCommit>,
    expectedSettingsPart: Int,
): Boolean {
    if (pending.isEmpty()) return expectedSettingsPart == 0
    if (group.firstOrNull() != Snapshot.PendingTools(emptyList())) return false
    var part = 1
    for (record in pending) {
        val item = group.getOrNull(part++) ?: return false
        when (record) {
            is PendingAwait -> if (
                item !is StableAwait ||
                item.callId != record.callId ||
                item.itemId != record.itemId ||
                item.arguments != record.arguments ||
                item.result !is StableAwaitEventResult.Output
            ) {
                return false
            }
            is PendingSpawnTerminalAwait -> if (
                item !is StableSpawnTerminal ||
                item.callId != record.callId ||
                item.itemId != record.itemId ||
                item.arguments != record.arguments
            ) {
                return false
            }
            else -> return false
        }
    }
    return expectedSettingsPart == part
}
