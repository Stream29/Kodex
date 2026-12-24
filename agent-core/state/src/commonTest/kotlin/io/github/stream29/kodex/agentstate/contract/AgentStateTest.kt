package io.github.stream29.kodex.agentstate.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitIntent
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import kotlin.time.Instant
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.agentstorage.contract.validateCommitBatch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val agentStateTest by testSuite {
    test("provider write ownership survives only index drift on a running turn") {
        val clock = TurnClock(1L)
        val actual = MainTrackFrontier(RevertClock(0L), clock, 2L)
        assertFalse(MainTrackFrontierMismatchException(clock, 1L, actual, stopped = false).isProviderWriteOwnershipLost())
        assertTrue(MainTrackFrontierMismatchException(clock, 2L, actual, stopped = true).isProviderWriteOwnershipLost())
        val advanced = MainTrackFrontier(RevertClock(0L), TurnClock(2L), 2L)
        assertTrue(MainTrackFrontierMismatchException(clock, 2L, advanced, stopped = false).isProviderWriteOwnershipLost())
        assertTrue(RevertClockMismatchException(RevertClock(0L), RevertClock(1L)).isProviderWriteOwnershipLost())
        assertFalse(IllegalStateException("unknown storage error").isProviderWriteOwnershipLost())
    }

    test("zero head, terminal projections and lazy decoding") {
        assertEquals(0L, TimelineHead(RevertClock(0), 0).headIndex)
        assertEquals(AgentState.Empty, projectAgentState(null, emptyList()) { error("empty") })
        for (type in listOf(CommitType.AssistantMessageFinal, CommitType.CompactionPoint, CommitType.CompletedSuccess)) {
            assertEquals(CommitType.CompletedSuccess, type.atSafePoint())
            assertEquals(AgentState.Completed.Success, projectAgentState(type, emptyList()) { error("unneeded") })
        }
        assertEquals(AgentState.Completed.Failure("failed", false),
            projectAgentState(CommitType.CompletedFailure, emptyList()) { Completed.Failure("failed") })
    }

    test("pending overrides the group and completion appends an explicit reset") {
        val await = PendingAwaitIntent("a", arguments = AwaitEventArguments(message = "Wait", timeoutSeconds = 1))
            .anchor(Instant.fromEpochMilliseconds(0))
        assertEquals(AgentState.AwaitPending(listOf(await)), projectAgentState(null, listOf(await)) { error("unneeded") })
        val pending = listOf(PendingAcpToolCall("call", "read"), await)
        assertEquals(AgentState.ToolPending(pending), projectAgentState(CommitType.CompletedFailure, pending) { error("unneeded") })
        val group = validateCommitBatch(listOf(Completed.Success)) { pending }
        assertEquals(Snapshot.PendingTools(emptyList()), group.last())
        assertFailsWith<IllegalArgumentException> { validateCommitBatch(listOf(Resume(), Completed.Success)) { emptyList() } }
    }

    test("same-group Resume wins on either side of a checkpoint") {
        val group = listOf<AgentCommit>(Resume(), CompactionPoint.Summary("summary"))
        for (records in listOf(group, group.reversed())) {
            val decision = records.executionPositionInGroup { it.commitType }
            assertEquals(AgentState.Resuming, projectAgentState(decision?.commitType, emptyList()) { error("unused") })
        }
    }

    test("canPark reflects immediateOutcome on AwaitPending") {
        val unfrozen = PendingAwaitIntent(
            "a",
            arguments = AwaitEventArguments(message = "Wait", timeoutSeconds = 1, eventIds = listOf("agent:2:completed")),
        ).anchor(Instant.fromEpochMilliseconds(0))
        val frozen = unfrozen.copy(
            callId = "b",
            immediateOutcome = EventOutcome.Occurred(
                eventId = "agent:2:completed",
                occurredAt = Instant.fromEpochMilliseconds(0),
                payloadJson = "{}",
                ownerAgentId = AgentId(1),
            ),
        )
        assertTrue(AgentState.Completed.Success.canPark)
        assertTrue(AgentState.Completed.Failure("err", false).canPark)
        val parkedAwait = AgentState.AwaitPending(listOf(unfrozen))
        assertFalse(parkedAwait.hasImmediateOutcome)
        assertTrue(parkedAwait.canPark)

        val immediateOnly = AgentState.AwaitPending(listOf(frozen))
        assertTrue(immediateOnly.hasImmediateOutcome)
        assertFalse(immediateOnly.canPark)

        val mixedImmediate = AgentState.AwaitPending(listOf(unfrozen, frozen))
        assertTrue(mixedImmediate.hasImmediateOutcome)
        assertFalse(mixedImmediate.canPark)
    }
}
