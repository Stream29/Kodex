package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.cli.agent.*
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import kotlin.test.*

val agentRuntimeControlTest by testSuite {
    test("ACP history editing requires ready sync and an editable idle state") {
        val runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test-client"))
        val idle = AgentStateValue.AssistantMessage
        assertTrue(canEditHistory(AgentCoreSyncState.Ready, runner, idle, running = false))
        assertFalse(canEditHistory(AgentCoreSyncState.Ready, runner, idle, running = true))
        assertFalse(canEditHistory(AgentCoreSyncState.Busy, runner, idle, running = false))
        assertFalse(canEditHistory(AgentCoreSyncState.Reconnecting, runner, idle, running = false))
        assertFalse(canEditHistory(AgentCoreSyncState.Ready, runner, AgentStateValue.ExternalWrite, running = false))
    }
    test("running including manual compact is stoppable") {
        assertEquals(AgentRuntimeControl.Stop, AgentStateValue.Compacting.runtimeControl(true))
        assertEquals(AgentRuntimeControl.Stop, AgentStateValue.UserMessage.runtimeControl(true))
        assertFalse(AgentStateValue.AssistantMessage.canEditHistory(true))
    }
    test("idle pending input can be cleared") {
        val pending = AgentStateValue.ToolPending(listOf(PendingReadMedia(
            "media-1", arguments = ReadMediaToolArguments(path = "/tmp/example.png"),
        )))
        assertEquals(AgentRuntimeControl.ClearPending, pending.runtimeControl(false))
        assertTrue(pending.canEditHistory(false))
        assertFalse(pending.canCompact(false))
    }
    test("idle states derive controls without an execution aggregate") {
        assertEquals(AgentRuntimeControl.Resume, AgentStateValue.AssistantMessage.runtimeControl(false))
        assertTrue(AgentStateValue.AssistantMessage.canCompact(false))
        assertFalse(AgentStateValue.ExternalWrite.canEditHistory(false))
        assertFalse(AgentStateValue.RequestResponse.Started.canEditHistory(false))
    }
}
