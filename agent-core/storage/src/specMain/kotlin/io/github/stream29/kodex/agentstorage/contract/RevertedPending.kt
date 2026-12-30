package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus

public fun revertedControlSourceIds(
    commits: List<AgentCommit>,
    commandId: String?,
    decision: AgentCommit?,
): Map<Int, String> = if (commandId == null) emptyMap() else {
    val partIndex = if (decision == null) 0 else commits.lastIndex
    mapOf(partIndex to "control:$commandId")
}

public class RevertedPendingEvidence(suffix: Sequence<AgentCommit>) {
    private val bindingByCall = mutableMapOf<Pair<String, ResponseItemId?>, ScriptRunRef>()
    private val completedByCall = mutableMapOf<Pair<String, ResponseItemId?>, StableSpawnTerminal>()
    private val exitedByRef = mutableMapOf<ScriptRunRef, StableScriptRunExitedEvent>()

    init {
        for (commit in suffix) {
            when (commit) {
                is Snapshot.PendingTools -> for (record in commit.items) {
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
                is StableScriptRunExitedEvent -> commit.terminalId?.let { exitedByRef[it] = commit }
                else -> Unit
            }
        }
    }

    public fun terminalRef(record: PendingRecord): ScriptRunRef? = when (record) {
        is PendingSpawnTerminal -> record.terminalId ?: bindingByCall[record.callId to record.itemId]
        is PendingSpawnTerminalAwait -> record.terminalId
        else -> null
    }

    public fun settle(
        record: PendingRecord,
        durableTerminalStatus: (ScriptRunRef) -> String? = { null },
    ): AgentCommit? = when (record) {
        is PendingSpawnTerminal -> terminalResult(record.callId, record.itemId, record.arguments, terminalRef(record), durableTerminalStatus)
        is PendingSpawnTerminalAwait -> terminalResult(record.callId, record.itemId, record.arguments, record.terminalId, durableTerminalStatus)
        // Truncating history before a dispatch CAS does not prove a patch was never sent.
        is PendingPatch -> StablePatch(
            record.callId,
            record.itemId,
            record.diff,
            StablePatchToolExecutionResult.Failure(
                "UNKNOWN_OUTCOME: Patch may have been dispatched before history revert and will not be re-dispatched. Inspect the files before proceeding.",
            ),
        )
        else -> record.toFailedCommitOrNull("Interrupted by history revert; any external side effects were not undone.")
    }

    private fun terminalResult(
        callId: String,
        itemId: ResponseItemId?,
        arguments: SpawnTerminalArguments,
        ref: ScriptRunRef?,
        durableTerminalStatus: (ScriptRunRef) -> String?,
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
        public val types: Set<CommitType> =
            setOf(CommitType.SnapshotPendingTools, CommitType.WorkCompletedTool, CommitType.WorkEvent)
    }
}

/** Commit types in a retained prefix that may carry private, encrypted, or provider-bound payloads. */
public val RevertPrivateContentCommitTypes: Set<CommitType> = setOf(
    CommitType.WorkReasoning,
    CommitType.CompactionPoint,
    CommitType.LogProviderRequest,
    CommitType.LogOther,
)
