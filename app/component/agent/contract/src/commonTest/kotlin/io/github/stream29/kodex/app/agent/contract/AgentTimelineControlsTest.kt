package io.github.stream29.kodex.app.agent.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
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
import kotlin.test.assertTrue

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
            assertTrue(source.vm.inProgress.value)
            assertEquals(TimelineHead(RevertClock(2), 10), source.head.value)
            assertEquals("existing draft", draft)
            source.claim()
            source.head.value = TimelineHead(RevertClock(2), 11)
            runCurrent()
            assertFalse(edit.isCompleted)
            source.head.value = TimelineHead(RevertClock(3), 7)
            edit.await()
            assertEquals("captured history text", draft)
            assertFalse(source.vm.inProgress.value)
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
            assertFalse(source.vm.inProgress.value)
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
            assertFalse(source.vm.inProgress.value)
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
            assertFalse(source.vm.inProgress.value)
        }
    }
    test("compact needs a new checkpoint, not just Head advance or queue removal") {
        runTest {
            val source = TimelineFixture(backgroundScope, conflateQueue = true)
            val compact = async { source.vm.compact() }
            runCurrent()
            assertIs<TurnControl.Compact>(source.submitted)
            source.publish(11, compactionAt = 10)
            runCurrent()
            assertFalse(compact.isCompleted)
            source.head.value = TimelineHead(RevertClock(2), 12)
            runCurrent()
            assertFalse(compact.isCompleted)
            source.publish(12, compactionAt = 12)
            compact.await()
            assertFalse(source.vm.inProgress.value)
        }
    }
    test("clear pending does not confirm a partially cleared snapshot") {
        runTest {
            val source = TimelineFixture(backgroundScope)
            val clear = async { source.vm.clearPending() }
            runCurrent()
            assertIs<TurnControl.ClearPending>(source.submitted)
            source.claim()
            source.publish(11, pending = listOf(PendingReadMedia(
                "tool", arguments = ReadMediaToolArguments(path = "/tmp/image.png"),
            )))
            runCurrent()
            assertFalse(clear.isCompleted)
            source.publish(12)
            clear.await()
            assertFalse(source.vm.inProgress.value)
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
            assertFalse(source.vm.inProgress.value)
        }
    }
}

internal class TimelineFixture(
    owner: CoroutineScope,
    rejectDuringSubmission: Boolean = false,
    conflateQueue: Boolean = false,
    initialTurn: TurnState = TurnState.NotActive,
    initialQueueVersion: Long = 0L,
    var wrongReceiptId: String? = null,
) : AgentTurnObservations {
    override val head = MutableStateFlow(TimelineHead(RevertClock(2), 10))
    override val turnState = MutableStateFlow(initialTurn)
    override val controls = MutableStateFlow(ControlsSnapshot(initialQueueVersion, emptyList()))
    override val turnErrors = MutableSharedFlow<TurnError>()
    var submitted: TurnControl? = null
    private val publishedCore = MutableStateFlow<AgentSnapshotResult?>(null)

    init { publish(10) }

    val vm = createAgentTimelineControls(owner, this, publishedCore) { command ->
        check(submitted == null)
        submitted = command
        if (rejectDuringSubmission) {
            turnErrors.emit(TurnError("unrelated", "revert", "OTHER", "Unrelated error"))
            turnErrors.emit(TurnError(command.commandId, "revert", "CONFLICT", "History changed"))
        } else if (wrongReceiptId == null && initialQueueVersion == 0L) {
            controls.value = ControlsSnapshot(1, listOf(command))
            if (conflateQueue) claim()
        }
        TurnControlAccepted(wrongReceiptId ?: command.commandId)
    }

    fun claim() { controls.value = ControlsSnapshot(2, emptyList()) }

    fun publish(
        index: Int,
        compactionAt: Int? = null,
        pending: List<PendingRecord> = emptyList(),
        coreClock: RevertClock = head.value.revertClock,
    ) {
        head.value = head.value.copy(headIndex = index)
        publishedCore.value = AgentSnapshotResult.Core(
            TimelineHead(coreClock, index),
            AgentCoreView(
                state = if (pending.isEmpty()) AgentStateSnapshot.Empty else AgentStateSnapshot.ToolPending(pending),
                settings = KodexAgentSettings(
                    cwd = AgentCwd("env-1", "/work"),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("p1", OpenAiModelId("m1"))),
                ),
                settingsCommitIndex = 0,
                previousSettingsCwd = null,
                ask = null,
                pending = pending,
                llmRequestMeta = null,
                latestResponseTpsSample = null,
                lastStreamInvalidatingIndex = null,
                lastCompactionIndex = compactionAt,
                activeTurnStart = null,
                updatedAt = null,
            ),
        )
    }
}
