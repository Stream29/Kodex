package io.github.stream29.kodex.agentstate.test

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val agentStateFixtureTest by testSuite {
    test("projects all eight durable phases, ignoring continuation metadata and fencing old history positions") {
        val fixture = AgentStateFixture(
            KodexAgentSettings(
                cwd = AgentCwd("fixture", "."),
                runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("fixture")),
            ),
        )
        val command = SpawnTerminalArguments(cmd = "pwd", name = "Inspect cwd", timeout = 2)
        val ordinary = PendingCommandExecution(callId = "spawn", action = PendingCommandExecutionAction.SpawnTerminal(command))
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
            StableAssistantMessage(listOf(ContentItem.OutputText("working")), phase = MessagePhase.Commentary),
            StableContinuationInvalid(),
        )
        assertEquals(AgentState.AssistantCommentary, fixture.stateAt(commentary))
        fixture.append(UnstableSnapshot(listOf(ordinary, await)))
        assertEquals(AgentState.ToolPending(listOf(ordinary, await)), fixture.currentState())
        fixture.append(UnstableSnapshot(listOf(spawnAwait, await)))
        assertEquals(AgentState.AwaitPending(listOf(spawnAwait, await)), fixture.currentState())
        fixture.append(UnstableSnapshot(emptyList()), StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed")))
        assertEquals(AgentState.ToolCompleted, fixture.currentState())
        fixture.append(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer))
        assertEquals(AgentState.AssistantFinal, fixture.currentState())
        fixture.append(StableContextCompaction(encryptedContent = "fixture"))
        assertEquals(AgentState.Compacted, fixture.currentState())
        assertEquals(AgentState.UserMessage, fixture.stateAt(user))

        val frontier = fixture.storage.currentMainTrackFrontier()
        fixture.storage.revertTo(frontier.revertClock, frontier.turnClock, user.headIndex)
        assertFailsWith<RevertClockMismatchException> { fixture.stateAt(user) }
        assertEquals(AgentState.UserMessage, fixture.currentState())
    }
}
