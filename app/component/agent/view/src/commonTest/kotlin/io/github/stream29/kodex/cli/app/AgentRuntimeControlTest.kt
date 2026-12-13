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
import io.github.stream29.kodex.app.agent.contract.ComposerFailure
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.cli.agent.AgentIdleControl.*
import io.github.stream29.kodex.cli.agent.ComposerPrimaryAction
import io.github.stream29.kodex.cli.agent.ComposerPrimaryAction.Send
import io.github.stream29.kodex.cli.agent.ComposerPrimaryAction.Stop
import io.github.stream29.kodex.cli.agent.composerPrimaryAction
import io.github.stream29.kodex.cli.agent.idleControls
import io.github.stream29.kodex.cli.agent.isCancelling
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
    AgentStateSnapshot.Error(canResume = false, canCompact = false) to emptyList(),
    AgentStateSnapshot.Error(canResume = false, canCompact = true) to listOf(Compact),
    AgentStateSnapshot.Error(canResume = true, canCompact = false) to listOf(Resume),
    AgentStateSnapshot.Error(canResume = true, canCompact = true) to listOf(Resume, Compact),
    AgentStateSnapshot.ToolCompleted to listOf(Resume, Compact),
    AgentStateSnapshot.Compacted to emptyList(),
    AgentStateSnapshot.ToolPending(listOf(PendingReadMedia(
        "media-1", arguments = ReadMediaToolArguments(path = "/tmp/example.png"),
    ))) to listOf(Resume, ClearPending),
) + awaits.associate { AgentStateSnapshot.AwaitPending(listOf(it)) to listOf(ClearPending) }

val agentRuntimeControlTest by testSuite {
    matrix.forEach { (state, expected) ->
        val phase = when (state) {
            is AgentStateSnapshot.AwaitPending -> "AwaitPending (${state.events.single().toolName})"
            is AgentStateSnapshot.Error -> "Error(canResume=${state.canResume}, canCompact=${state.canCompact})"
            else -> state::class.simpleName
        }
        test("idle $phase projects $expected") {
            assertEquals(expected, state.idleControls())
        }
    }
    test("only the Cancelling phase of an active turn is cancelling") {
        assertFalse(TurnState.NotActive.isCancelling())
        val phases = listOf(TurnPhase.Running, TurnPhase.RequestLlm(), TurnPhase.ExecuteTool,
            TurnPhase.Compacting, TurnPhase.Cancelling)
        for (phase in phases) {
            val active = TurnState.Active(TurnLeaseId("test-lease"), TurnClock(1), phase)
            assertEquals(phase == TurnPhase.Cancelling, active.isCancelling(), phase.toString())
        }
    }
    test("composer projects all ten idle, running and cancelling truth-table rows") {
        val idle = TurnState.NotActive
        val running = TurnState.Active(TurnLeaseId("test-lease"), TurnClock(1), TurnPhase.Running)
        val cancelling = running.copy(phase = TurnPhase.Cancelling)
        val ready = AgentCoreSyncState.Ready
        val notReady = AgentCoreSyncState.entries.filter { it != ready }
        val blank = ComposerState(ComposerOwnerId("agent-1"), text = " \t\n")
        val draft = ComposerState(blank.ownerId, text = "steer")
        val failed = draft.copy(submission = ComposerSubmissionState.Failed(ComposerFailure("Retry")))
        val submitting = draft.copy(submission = ComposerSubmissionState.Submitting("submit-1"))
        fun row(
            number: Int,
            expected: ComposerPrimaryAction,
            turn: TurnState,
            composer: ComposerState,
            coreSync: AgentCoreSyncState = ready,
            providerRequired: Boolean = false,
        ) = assertEquals(expected, composerPrimaryAction(turn, composer, coreSync, providerRequired), "row $number")

        for (sync in AgentCoreSyncState.entries) {
            for (providerRequired in listOf(false, true)) {
                row(1, Send(false), idle, blank, sync, providerRequired)
                row(6, Stop(enabled = false, cancelling = true), cancelling, blank, sync, providerRequired)
                row(10, Send(false), cancelling, draft, sync, providerRequired)
            }
        }
        for (editable in listOf(draft, failed)) {
            row(2, Send(true), idle, editable)
            row(7, Send(true), running, editable)
            row(4, Stop(enabled = true, cancelling = false), running, blank.copy(submission = editable.submission))
        }
        for (sync in notReady) {
            row(3, Send(false), idle, draft, sync)
            row(5, Stop(enabled = false, cancelling = false), running, blank, sync)
        }
        row(3, Send(false), idle, draft, providerRequired = true)
        row(3, Send(false), idle, submitting)
        row(4, Stop(enabled = true, cancelling = false), running, blank, providerRequired = true)
        row(8, Send(false), running, submitting)
        row(9, Send(false), running, draft, providerRequired = true)
        assertEquals(Send(false), composerPrimaryAction(running, draft, AgentCoreSyncState.Busy, false))
        assertEquals(Send(false), composerPrimaryAction(running, draft.copy(submitEnabled = false), ready, false))
        assertEquals(Send(false), composerPrimaryAction(idle, draft.copy(lifecycle = ComposerLifecycle.Closed), ready, false))
    }
    test("history editing requires ready sync and no active turn") {
        assertTrue(canEditHistory(AgentCoreSyncState.Ready, TurnState.NotActive))
        assertFalse(canEditHistory(AgentCoreSyncState.Busy, TurnState.NotActive))
        assertFalse(canEditHistory(AgentCoreSyncState.Reconnecting, TurnState.NotActive))
        assertFalse(canEditHistory(AgentCoreSyncState.Ready, TurnState.Active(TurnLeaseId("test-lease"))))
    }
}
