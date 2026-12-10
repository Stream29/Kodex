package io.github.stream29.kodex.app.agent.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
val agentTimelineControlsTest by testSuite {
    test("202 does not clear history or refill a draft; a matching new RevertClock releases Revert and edit") {
        runTest {
            val source = TimelineFixture(backgroundScope)
            var draft = "existing draft"
            val edit = async {
                source.vm.revert(8, RevertClock(2))
                draft = "captured history text"
            }
            runCurrent()
            val command = assertIs<TurnControl.Revert>(source.submitted)
            assertEquals(8, command.untilExclusive)
            assertEquals(RevertClock(2), command.targetEpoch)
            assertEquals(AgentTimelineControlFeedback.Accepted(AgentTimelineControlKind.Revert, command.commandId),
                source.vm.feedback.value)
            assertEquals(TimelineHead(RevertClock(2), 10), source.head.value)
            assertEquals("existing draft", draft)
            source.claim()
            source.head.value = TimelineHead(RevertClock(2), 11)
            runCurrent()
            assertFalse(edit.isCompleted)
            source.head.value = TimelineHead(RevertClock(3), 7)
            edit.await()
            assertEquals("captured history text", draft)
            assertEquals(AgentTimelineControlOutcome.Applied(source.head.value), source.settled())
        }
    }
    test("Revert confirms an epoch advance even when Head retains its index") {
        runTest {
            val source = TimelineFixture(backgroundScope)
            val revert = async { source.vm.revert(11, RevertClock(2)) }
            runCurrent()
            source.claim()
            source.head.value = TimelineHead(RevertClock(3), 10)
            revert.await()
            assertEquals(AgentTimelineControlOutcome.Applied(source.head.value), source.settled())
        }
    }
    test("matching rejection before 202 is retained; unrelated errors and draft are untouched") {
        runTest {
            val source = TimelineFixture(backgroundScope, rejectDuringSubmission = true)
            var draft = "existing draft"
            val failure = assertFailsWith<AgentTimelineControlRejected> {
                source.vm.revert(8, RevertClock(2))
                draft = "old history text"
            }
            assertEquals("CONFLICT", failure.error.code)
            assertEquals(source.submitted?.commandId, failure.error.commandId)
            assertEquals("existing draft", draft)
            assertEquals(AgentTimelineControlOutcome.Rejected(failure.error), source.settled())
        }
    }
    test("claimed Revert stays unresolved during execution, then becomes unknown without changing the draft") {
        runTest {
            val source = TimelineFixture(backgroundScope)
            var draft = "existing draft"
            val revert = async {
                assertFailsWith<AgentTimelineControlOutcomeUnknown> {
                    source.vm.revert(8, RevertClock(2))
                    draft = "old history text"
                }
            }
            runCurrent()
            source.turnState.value = TurnState.Active(TurnLeaseId("lease"))
            source.claim()
            advanceTimeBy(3_000)
            assertFalse(revert.isCompleted)
            source.turnState.value = TurnState.NotActive
            assertEquals(source.submitted?.commandId, revert.await().commandId)
            assertEquals("existing draft", draft)
            assertEquals(AgentTimelineControlOutcome.Unknown, source.settled())
        }
    }
    test("compact needs a new checkpoint, not just Head advance or queue removal") {
        runTest {
            val source = TimelineFixture(backgroundScope, conflateQueue = true)
            val compact = async { source.vm.compact() }
            runCurrent()
            assertIs<TurnControl.Compact>(source.submitted)
            source.head.value = TimelineHead(RevertClock(2), 11)
            runCurrent()
            assertFalse(compact.isCompleted)
            source.compactionAt = 12
            source.head.value = TimelineHead(RevertClock(2), 12)
            assertEquals(AgentTimelineControlOutcome.Applied(source.head.value), compact.await())
        }
    }
    test("clear pending does not confirm a partially cleared snapshot") {
        runTest {
            val source = TimelineFixture(backgroundScope)
            val clear = async { source.vm.clearPending() }
            runCurrent()
            assertIs<TurnControl.ClearPending>(source.submitted)
            source.claim()
            source.pendingSnapshot = IndexedAgentCommit(11, UnstableSnapshot(listOf(PendingReadMedia(
                "tool", arguments = ReadMediaToolArguments(path = "/tmp/image.png"),
            ))), Instant.fromEpochSeconds(1))
            source.head.value = TimelineHead(RevertClock(2), 11)
            runCurrent()
            assertFalse(clear.isCompleted)
            source.pendingSnapshot = source.pendingSnapshot!!.copy(index = 12, commit = UnstableSnapshot(emptyList()))
            source.head.value = TimelineHead(RevertClock(2), 12)
            assertEquals(AgentTimelineControlOutcome.Applied(source.head.value), clear.await())
        }
    }
    test("stale Revert never submits; caller cancellation does not cancel accepted reconciliation") {
        runTest {
            val source = TimelineFixture(backgroundScope)
            assertFailsWith<RevertClockMismatchException> { source.vm.revert(8, RevertClock(1)) }
            assertNull(source.submitted)
            val revert = async { source.vm.revert(8, RevertClock(2)) }
            runCurrent()
            revert.cancelAndJoin()
            source.claim()
            source.head.value = TimelineHead(RevertClock(3), 7)
            runCurrent()
            assertEquals(AgentTimelineControlOutcome.Applied(source.head.value), source.settled())
        }
    }
}

private class TimelineFixture(
    owner: CoroutineScope,
    rejectDuringSubmission: Boolean = false,
    conflateQueue: Boolean = false,
) : AgentTurnObservations, KodexAgentStorage {
    override val head = MutableStateFlow(TimelineHead(RevertClock(2), 10))
    override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
    override val controls = MutableStateFlow(ControlsSnapshot(0, emptyList()))
    override val turnErrors = MutableSharedFlow<TurnError>()
    var submitted: TurnControl? = null
    var compactionAt: Int? = null
    var pendingSnapshot: IndexedAgentCommit? = null
    val vm = createAgentTimelineControls(owner, this, this) { command ->
        check(submitted == null)
        submitted = command
        if (rejectDuringSubmission) {
            turnErrors.emit(TurnError("unrelated", "revert", "OTHER", "Unrelated error"))
            turnErrors.emit(TurnError(command.commandId, "revert", "CONFLICT", "History changed"))
        } else {
            controls.value = ControlsSnapshot(1, listOf(command))
            if (conflateQueue) claim()
        }
        TurnControlAccepted(command.commandId)
    }

    fun claim() { controls.value = ControlsSnapshot(2, emptyList()) }
    fun settled(): AgentTimelineControlOutcome = assertIs<AgentTimelineControlFeedback.Settled>(vm.feedback.value).outcome
    override suspend fun currentHead() = head.value
    override suspend fun currentMainTrackFrontier() = error("Not used for timeline controls")
    override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?): Int {
        assertEquals(AgentCommitType.CompactionCheckpointTypes, types)
        assertEquals(head.value.revertClock, expectedRevertClock)
        return if (compactionAt?.let { it in range } == true) 1 else 0
    }
    override suspend fun getFirstCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int,
        expectedRevertClock: RevertClock?) = error("Not used for timeline controls")
    override suspend fun getLastCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int,
        expectedRevertClock: RevertClock?): List<IndexedAgentCommit> {
        assertEquals(AgentCommitType.UnstableTypes, types)
        assertEquals(head.value.revertClock, expectedRevertClock)
        return listOfNotNull(pendingSnapshot?.takeIf { it.index in range })
    }
}
