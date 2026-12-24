package io.github.stream29.kodex.agentstate.test

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val agentStateFixtureTest by testSuite {
    test("projects durable phases, ignoring continuation metadata and fencing old history positions") {
        val fixture = AgentStateFixture(
            KodexAgentSettings(
                cwd = AgentCwd("fixture", "."),
                runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("fixture")),
            ),
        )
        val command = SpawnTerminalArguments(cmd = "pwd", name = "Inspect cwd", timeout = 2)
        val ordinary = PendingSpawnTerminal(callId = "spawn", arguments = command)
        val startedAt = Instant.fromEpochSeconds(1_700_000_000)
        val spawnAwait = PendingSpawnTerminalAwait(
            callId = ordinary.callId,
            arguments = command,
            terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
            startedAt = startedAt,
            timeoutAt = startedAt + 2.seconds,
        )
        val await = PendingAwait(
            callId = "await",
            arguments = AwaitEventArguments(message = "Wait for the next input", timeoutSeconds = 3),
            timeoutAt = startedAt + 3.seconds,
        )

        assertEquals(AgentState.Empty, fixture.currentState())
        val user = fixture.append(StableUserMessage(listOf(ContentItem.InputText("start"))))
        assertEquals(AgentState.UserMessage, fixture.stateAt(user))
        val commentary = fixture.append(
            AssistantMessage.Commentary(listOf(ContentItem.OutputText("working"))),
            Continuation.Invalid(),
        )
        assertEquals(AgentState.AssistantCommentary, fixture.stateAt(commentary))
        fixture.append(Snapshot.PendingTools(listOf(ordinary, await)))
        assertEquals(AgentState.ToolPending(listOf(ordinary, await)), fixture.currentState())
        fixture.append(Snapshot.PendingTools(listOf(spawnAwait, await)))
        assertEquals(AgentState.AwaitPending(listOf(spawnAwait, await)), fixture.currentState())
        fixture.append(Snapshot.PendingTools(emptyList()), StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed")))
        assertEquals(AgentState.ToolCompleted, fixture.currentState())
        fixture.append(AssistantMessage.Final(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer))
        assertEquals(AgentState.Completed.Success, fixture.currentState())
        fixture.append(CompactionPoint.Native(encryptedContent = "fixture"), Resume())
        assertEquals(AgentState.Resuming, fixture.currentState())
        assertEquals(AgentState.UserMessage, fixture.stateAt(user))

        val frontier = fixture.storage.currentMainTrackFrontier()
        fixture.storage.revertTo(frontier.revertClock, frontier.turnClock, user.headIndex, resume = false)
        assertFailsWith<RevertClockMismatchException> { fixture.stateAt(user) }
        assertEquals(AgentState.Completed.Success, fixture.currentState())
    }
}
