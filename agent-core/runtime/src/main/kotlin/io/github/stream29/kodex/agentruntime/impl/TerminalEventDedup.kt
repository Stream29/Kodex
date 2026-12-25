package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus

private val TerminalEvidenceTypes: Set<CommitType> = setOf(
    CommitType.WorkCompletedTool,
    CommitType.WorkEvent,
)

internal fun Iterable<AgentCommit>.terminalExitCandidateRefs(): Set<EnvironmentTerminalRef> =
    mapNotNullTo(HashSet()) { (it as? StableTerminalExitedEvent)?.terminalId }

/**
 * Resolves which terminal references in [candidateRefs] are already durably absorbed in retained
 * history `1L..upperBound` of [revertClock].
 *
 * A `TerminalExited(ref)` notice is absorbed iff retained history proves either:
 * 1. A real terminal exit/kill/disconnect for `ref` was already recorded (via a typed
 *    [StableSpawnTerminalResult.Output] with non-Running status or a prior
 *    [StableTerminalExitedEvent]), OR
 * 2. The `spawn_terminal` call for `ref` is already durably closed with `notify_on_exit = false`
 *    (matched via typed [StableSpawnTerminalResult.Output.value.terminalId], or for
 *    [StableSpawnTerminalResult.Failure] matched by exact `(callId, itemId)` identity to an
 *    earlier [PendingSpawnTerminalAwait] in `(index, partIndex)` order — never by parsing strings).
 *
 * Reads relevant typed commits in batches and stops as soon as all candidate refs are matched.
 * Anything not proven by current retained history (including epochless notices whose originating
 * call was rewound by Revert) is conservatively kept.
 */
internal suspend fun KodexAgentStorage.findAbsorbedTerminalRefs(
    revertClock: RevertClock,
    upperBound: Long,
    candidateRefs: Set<EnvironmentTerminalRef>,
): Set<EnvironmentTerminalRef> {
    if (upperBound < 0 || candidateRefs.isEmpty()) return emptySet()
    val absorbed = HashSet<EnvironmentTerminalRef>()
    val remaining = candidateRefs.toMutableSet()
    val latestFailPositions = HashMap<Pair<String, ResponseItemId?>, HistoryPosition>()

    val evidence = getCommitsIn(1L..upperBound, TerminalEvidenceTypes, revertClock)
    for (indexed in evidence) {
        when (val commit = indexed.commit) {
            is StableTerminalExitedEvent -> {
                val ref = commit.terminalId
                if (ref != null && remaining.remove(ref)) {
                    absorbed += ref
                    if (remaining.isEmpty()) return absorbed
                }
            }
            is StableSpawnTerminal -> {
                when (val result = commit.result) {
                    is StableSpawnTerminalResult.Output -> {
                        val ref = result.value.terminalId
                        if (ref != null && ref in remaining) {
                            val isTerminal = result.value.status != TerminalExecutionStatus.Running
                            if (isTerminal || !commit.arguments.notifyOnExit) {
                                remaining.remove(ref)
                                absorbed += ref
                                if (remaining.isEmpty()) return absorbed
                            }
                        }
                    }
                    is StableSpawnTerminalResult.Failure -> {
                        if (!commit.arguments.notifyOnExit) {
                            val key = commit.callId to commit.itemId
                            val position = indexed.position
                            val previous = latestFailPositions[key]
                            if (previous == null || position > previous) {
                                latestFailPositions[key] = position
                            }
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    if (remaining.isEmpty() || latestFailPositions.isEmpty()) return absorbed

    val maxFailIndex = latestFailPositions.values.maxOf { it.commitIndex }
    val snapshots = getCommitsIn(1L..maxFailIndex, setOf(CommitType.SnapshotPendingTools), revertClock)
    for (snapshotCommit in snapshots) {
        val snapshot = snapshotCommit.commit as? Snapshot.PendingTools ?: continue
        val snapshotPosition = snapshotCommit.position
        for (record in snapshot.items) {
            if (record !is PendingSpawnTerminalAwait || record.terminalId !in remaining) continue
            val latestFailPosition = latestFailPositions[record.callId to record.itemId] ?: continue
            if (snapshotPosition < latestFailPosition) {
                remaining.remove(record.terminalId)
                absorbed += record.terminalId
                if (remaining.isEmpty()) return absorbed
            }
        }
    }
    return absorbed
}
