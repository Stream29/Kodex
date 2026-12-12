package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.cli.agent.AgentRuntimeControl.*
import io.github.stream29.kodex.cli.agent.runtimeControls
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

private val awaits: List<PendingAwaitRecord> = listOf(
    PendingAwait(
        callId = "await-1",
        arguments = AwaitEventArguments(message = "wait", timeoutSeconds = 5),
        timeoutAt = Instant.fromEpochSeconds(5),
    ),
    PendingSpawnTerminalAwait(
        callId = "terminal-1",
        arguments = SpawnTerminalArguments(cmd = "echo done", name = "finish", timeout = 5),
        terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
        startedAt = Instant.fromEpochSeconds(0),
        timeoutAt = Instant.fromEpochSeconds(5),
    ),
)

private val matrix = mapOf(
    AgentStateSnapshot.Empty to emptyList(),
    AgentStateSnapshot.UserMessage to listOf(Resume, Compact),
    AgentStateSnapshot.AssistantCommentary to listOf(Resume, Compact),
    AgentStateSnapshot.AssistantFinal to listOf(Compact),
    AgentStateSnapshot.Error to listOf(Resume, Compact),
    AgentStateSnapshot.ToolCompleted to listOf(Resume, Compact),
    AgentStateSnapshot.Compacted to listOf(Compact),
    AgentStateSnapshot.ToolPending(listOf(PendingReadMedia(
        "media-1", arguments = ReadMediaToolArguments(path = "/tmp/example.png"),
    ))) to listOf(Resume, ClearPending),
) + awaits.associate { AgentStateSnapshot.AwaitPending(listOf(it)) to listOf(ClearPending) }

val agentRuntimeControlTest by testSuite {
    matrix.forEach { (state, expected) ->
        val phase = when (state) {
            is AgentStateSnapshot.AwaitPending -> "AwaitPending (${state.events.single().toolName})"
            else -> state::class.simpleName
        }
        test("idle $phase projects $expected") {
            assertEquals(expected, state.runtimeControls(TurnState.NotActive))
        }
    }
    test("every active turn phase overrides every durable phase with Stop") {
        val phases = listOf(TurnPhase.Running, TurnPhase.RequestLlm(), TurnPhase.ExecuteTool,
            TurnPhase.Compacting, TurnPhase.Cancelling)
        for (phase in phases) {
            val active = TurnState.Active(TurnLeaseId("test-lease"), TurnClock(1), phase)
            for (state in matrix.keys) assertEquals(listOf(Stop), state.runtimeControls(active))
        }
    }
    test("history editing requires ready sync and no active turn") {
        assertTrue(canEditHistory(AgentCoreSyncState.Ready, TurnState.NotActive))
        assertFalse(canEditHistory(AgentCoreSyncState.Busy, TurnState.NotActive))
        assertFalse(canEditHistory(AgentCoreSyncState.Reconnecting, TurnState.NotActive))
        assertFalse(canEditHistory(AgentCoreSyncState.Ready, TurnState.Active(TurnLeaseId("test-lease"))))
    }
}
