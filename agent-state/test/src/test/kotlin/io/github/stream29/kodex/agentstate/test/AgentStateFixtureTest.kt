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
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val agentStateFixtureTest by testSuite {
    test("projects all eight durable phases, ignoring continuation metadata and fencing old history positions") {
        val fixture = AgentStateFixture(
            KodexAgentSettings(
                cwd = AgentCwd("fixture", "."),
                runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("fixture")),
            ),
        )
        val ordinary = PendingSetCwd(callId = "cwd", rawCwd = ".")
        val await = PendingAwait(
            callId = "await",
            arguments = AwaitEventArguments(listOf(AwaitEventInput.UserMessage), "Wait for the next input"),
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
        fixture.append(UnstableSnapshot(listOf(await)))
        assertEquals(AgentState.AwaitPending(listOf(await)), fixture.currentState())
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
