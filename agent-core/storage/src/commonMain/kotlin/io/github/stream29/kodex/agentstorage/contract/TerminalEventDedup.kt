package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus

private const val TerminalDedupPageSize = 64

private val TerminalEvidenceTypes: Set<CommitType> = setOf(
    CommitType.WorkCompletedTool,
    CommitType.WorkEvent,
)

internal actual suspend fun KodexAgentStorage.findAbsorbedTerminalRefsDefault(
    revertClock: RevertClock,
    upperBound: Long,
    candidateRefs: Set<EnvironmentTerminalRef>,
): Set<EnvironmentTerminalRef> {
    if (upperBound < 0 || candidateRefs.isEmpty()) return emptySet()
    if (upperBound == 0L) {
        getLastCommitsIn(LongRange.EMPTY, emptySet(), 0, revertClock)
        return emptySet()
    }
    val absorbed = HashSet<EnvironmentTerminalRef>()
    val remaining = candidateRefs.toMutableSet()
    val latestFailPositions = HashMap<Pair<String, ResponseItemId?>, HistoryPosition>()

    var end = upperBound
    while (end >= 1L && remaining.isNotEmpty()) {
        val page = getLastCommitsIn(1L..end, TerminalEvidenceTypes, TerminalDedupPageSize, revertClock)
        if (page.isEmpty()) break
        for (indexed in page.asReversed()) {
            when (val commit = indexed.commit) {
                is StableTerminalExitedEvent -> {
                    val ref = commit.terminalId
                    if (ref != null && remaining.remove(ref)) {
                        absorbed += ref
                        if (remaining.isEmpty()) return absorbed
                    }
                }
                is StableSpawnTerminal -> when (val result = commit.result) {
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
                else -> Unit
            }
        }
        end = page.first().commitIndex - 1L
    }

    if (remaining.isEmpty() || latestFailPositions.isEmpty()) return absorbed

    var snapEnd = latestFailPositions.values.maxOf { it.commitIndex }
    while (snapEnd >= 1L && remaining.isNotEmpty()) {
        val page = getLastCommitsIn(1L..snapEnd, setOf(CommitType.SnapshotPendingTools), TerminalDedupPageSize, revertClock)
        if (page.isEmpty()) break
        for (snapshotCommit in page.asReversed()) {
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
        snapEnd = page.first().commitIndex - 1L
    }
    return absorbed
}
