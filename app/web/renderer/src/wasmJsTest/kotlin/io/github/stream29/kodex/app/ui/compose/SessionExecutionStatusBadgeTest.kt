package io.github.stream29.kodex.app.ui.compose

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

val sessionExecutionStatusBadgeTest by testSuite {
    val pendingTool = AgentStateValue.ToolPending(
        listOf(PendingReadMedia("call-1", arguments = ReadMediaToolArguments(path = "/tmp/a.png"))),
    )
    val pendingAwait = AgentStateValue.AwaitPending(
        listOf(PendingAwait("call-2", arguments = AwaitEventArguments(message = "wait", timeoutSeconds = 5), timeoutAt = Instant.fromEpochSeconds(5))),
    )
    val failure = AgentStateValue.Completed.Failure("boom", false)

    test("hides Pending tools and Error while active even when A67.Core unwraps Running") {
        assertNull(sessionExecutionPositionBadge(pendingTool, active = true))
        assertNull(sessionExecutionPositionBadge(AgentStateValue.Running(pendingTool), active = true))
        assertNull(sessionExecutionPositionBadge(failure, active = true))
        assertNull(sessionExecutionPositionBadge(AgentStateValue.Running(failure), active = true))
    }

    test("shows Pending tools and Error when idle and keeps Awaiting event in both states") {
        assertEquals("Pending tools", sessionExecutionPositionBadge(pendingTool, active = false))
        assertEquals("Error", sessionExecutionPositionBadge(failure, active = false))
        assertEquals("Awaiting event", sessionExecutionPositionBadge(pendingAwait, active = true))
        assertEquals("Awaiting event", sessionExecutionPositionBadge(AgentStateValue.Running(pendingAwait), active = true))
        assertEquals("Awaiting event", sessionExecutionPositionBadge(pendingAwait, active = false))
    }
}
