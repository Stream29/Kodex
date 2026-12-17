package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus

/** Never replace a completed tool's inferred terminal-event identity with the control identity. */
public fun revertedControlSourceIds(
    commits: List<AgentCommit>,
    commandId: String?,
    decision: AgentCommit?,
): Map<Int, String> = if (commandId == null) emptyMap() else {
    val ordinal = if (decision == null) 0 else commits.lastIndex
    mapOf(ordinal to "control:$commandId")
}

/** Evidence retained from the suffix before its rows are deleted. */
public class RevertedPendingEvidence(suffix: Sequence<AgentCommit>) {
    private val bindingByCall = mutableMapOf<Pair<String, ResponseItemId?>, EnvironmentTerminalRef>()
    private val completedByCall = mutableMapOf<Pair<String, ResponseItemId?>, StableSpawnTerminal>()
    private val exitedByRef = mutableMapOf<EnvironmentTerminalRef, StableTerminalExitedEvent>()

    init {
        for (commit in suffix) {
            when (commit) {
                is UnstableSnapshot -> for (record in commit.events) {
                    when (record) {
                        is PendingSpawnTerminal -> record.terminalId?.let { bindingByCall[record.callId to record.itemId] = it }
                        is PendingSpawnTerminalAwait -> bindingByCall[record.callId to record.itemId] = record.terminalId
                        else -> Unit
                    }
                }
                is StableSpawnTerminal -> {
                    val key = commit.callId to commit.itemId
                    // A prior speculative failure is not stronger than a real completed output.
                    val previous = completedByCall[key]
                    if (previous == null || commit.result is StableSpawnTerminalResult.Output) completedByCall[key] = commit
                    (commit.result as? StableSpawnTerminalResult.Output)?.value?.terminalId?.let { bindingByCall[key] = it }
                }
                is StableTerminalExitedEvent -> commit.terminalId?.let { exitedByRef[it] = commit }
                else -> Unit
            }
        }
    }

    public fun terminalRef(record: PendingRecord): EnvironmentTerminalRef? = when (record) {
        is PendingSpawnTerminal -> record.terminalId ?: bindingByCall[record.callId to record.itemId]
        is PendingSpawnTerminalAwait -> record.terminalId
        else -> null
    }

    /** Close old work without issuing it. Hosted search has no client-created output and is only retired. */
    public fun settle(
        record: PendingRecord,
        durableTerminalStatus: (EnvironmentTerminalRef) -> String? = { null },
    ): AgentCommit? = when (record) {
        is PendingSpawnTerminal -> terminalResult(record.callId, record.itemId, record.arguments, terminalRef(record), durableTerminalStatus)
        is PendingSpawnTerminalAwait -> terminalResult(record.callId, record.itemId, record.arguments, record.terminalId, durableTerminalStatus)
        else -> record.toFailedCommitOrNull("Interrupted by history revert; any external side effects were not undone.")
    }

    private fun terminalResult(
        callId: String,
        itemId: ResponseItemId?,
        arguments: SpawnTerminalArguments,
        ref: EnvironmentTerminalRef?,
        durableTerminalStatus: (EnvironmentTerminalRef) -> String?,
    ): StableSpawnTerminal {
        val prior = completedByCall[callId to itemId]
        val output = prior?.result as? StableSpawnTerminalResult.Output
        if (prior != null && output != null && output.value.status != TerminalExecutionStatus.Running) return prior
        val status = ref?.let { durableTerminalStatus(it) ?: exitedByRef[it]?.notice }
        if (status == null && prior != null) return prior
        val message = if (status != null) {
            "Terminal ${ref.value} had already terminated before revert: $status"
        } else {
            "UnknownOutcome: terminal ${ref?.value ?: "unknown"} may have been dispatched before revert and will not be re-dispatched."
        }
        return StableSpawnTerminal(callId, itemId, arguments, StableSpawnTerminalResult.Failure(message))
    }

    public companion object {
        public val types: Set<AgentCommitType> =
            setOf(AgentCommitType.UnstableSnapshot, AgentCommitType.ToolSpawnTerminal, AgentCommitType.EventTerminalExited)
    }
}
