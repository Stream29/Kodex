package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.matchesSwitchGroup
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.normalizeEffort
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef

internal data class ReconfigureReceipt(
    val source: IndexedAgentCommit,
    val group: List<AgentCommit>,
    val change: ConfirmedChange?, // Occupied source without a matching switch is a conflict.
)

internal data class ConfirmedChange(
    val previous: KodexAgentSettings,
    val applied: KodexAgentSettings,
    val compacted: Boolean,
    val reused: Boolean,
    val disable: List<EnvironmentTerminalRef>,
) {
    fun matches(target: KodexAgentSettings): Boolean = applied == if (!compacted) target else target.copy(
        windowNumber = target.windowNumber + 1, previousWindowId = target.windowId, windowId = applied.windowId,
    )
}

internal suspend fun KodexAgentStorage.reconfigureReceipt(
    command: TurnControl.ReconfigureExecution,
    epoch: RevertClock,
    admitted: KodexAgentSettings? = null,
): ReconfigureReceipt? {
    val head = currentHead()
    if (head.revertClock != epoch) throw RevertClockMismatchException(epoch, head.revertClock)
    val source = findSourceRow("control:${command.commandId}", head) ?: return null
    val index = source.commitIndex
    check(index <= head.headIndex)
    val rows = getCommitsIn(index..index, expectedRevertClock = epoch)
    check(rows.isNotEmpty() && rows.indices.all { rows[it].commitIndex == index && rows[it].partIndex == it })
    check(rows.getOrNull(source.partIndex)?.commit == source.commit) { "Inconsistent switch source at ${source.position}" }
    val group = rows.map { it.commit }
    return ReconfigureReceipt(source, group, confirmChange(command, epoch, source, group, admitted))
}

private suspend fun KodexAgentStorage.confirmChange(
    command: TurnControl.ReconfigureExecution,
    epoch: RevertClock,
    source: IndexedAgentCommit,
    group: List<AgentCommit>,
    admitted: KodexAgentSettings?,
): ConfirmedChange? {
    val applied = source.commit as? KodexAgentSettings ?: return null
    val before = source.commitIndex - 1
    if (before == 0L) return null
    val previous = getLastCommitsIn(1L..before, setOf(CommitType.SnapshotLlmSettings), 1, epoch)
        .lastOrNull()?.commit as? KodexAgentSettings ?: return null
    val pending = (getEffectivePendingCommitAt(before, epoch)?.commit as? Snapshot.PendingTools)?.items.orEmpty()
    val disable = mutableListOf<EnvironmentTerminalRef>()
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
    val compacted = group.getOrNull(part) is CompactionPoint
    if (compacted) {
        if (applied.windowId.isBlank() || applied.windowId == previous.windowId) return null
        part++
    }
    val cursor = latestActiveContinuationWithIndex(epoch.value, before)?.cursor
    val invalid = group.getOrNull(part) as? Continuation.Invalid
    if (invalid != null) {
        if (cursor == null || invalid != Continuation.Invalid(SwitchLlmInvalidationReason,
                (cursor as? Continuation.Acp)?.lastDispatchedCommitIndex)) return null
        part++
    }
    val reused = cursor != null && invalid == null
    if (reused && (compacted || cursor is Continuation.Acp && pending.isNotEmpty())) return null
    if (command.resume && group.getOrNull(part++) != Resume()) return null
    if (!matchesSwitchGroup(before, epoch, cursor, group.subList(0, part), group)) return null

    val change = ConfirmedChange(previous, applied, compacted, reused, disable)
    if (admitted != null) return change.takeIf { admitted == applied || it.matches(admitted) }

    // Replay only the pure admission rules. Defaults selected at execution belong to history, not today's catalog.
    val historical = ExecutionAdmission(
        resolveResponses = { old, patch ->
            val selected = (applied.runner as? AgentRunnerSettings.Responses)?.providerConfig
            selected?.takeIf {
                val sameProvider = old?.takeIf { prior -> prior.providerId == it.providerId }
                val inherited = sameProvider?.takeIf { prior -> prior.model == it.model }
                val effort = patch.reasoningEffort ?: inherited?.reasoningEffort
                (patch.providerId ?: old?.providerId ?: it.providerId) == it.providerId &&
                    (patch.model ?: sameProvider?.model ?: it.model) == it.model &&
                    (effort == null || effort == it.reasoningEffort || effort.matchesStoredAlias(it.reasoningEffort)) &&
                    (patch.serviceTier ?: inherited?.serviceTier ?: it.serviceTier) == it.serviceTier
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
    return change.takeIf {
        !target.unchanged && it.matches(target.settings)
    }
}

// The settings row does not store the protocol. A legacy spelling can only have
// been admitted if its normalization produced the recorded, known effort.
private fun ReasoningEffort.matchesStoredAlias(stored: ReasoningEffort): Boolean =
    this !is ReasoningEffort.Known && stored is ReasoningEffort.Known &&
        OpenAiResponsesProtocol.entries.any { it.normalizeEffort(this) == stored }
