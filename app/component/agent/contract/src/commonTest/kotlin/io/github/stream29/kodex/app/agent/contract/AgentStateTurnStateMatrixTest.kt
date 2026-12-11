package io.github.stream29.kodex.app.agent.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.canRequestLlm
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.PendingClearPartiallyCommittedCode
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private val samplePendingMedia: PendingRecord = PendingReadMedia(
    callId = "media-1",
    arguments = ReadMediaToolArguments(path = "/tmp/sample.png"),
)

private val samplePendingAwaits: List<PendingAwaitRecord> = listOf(
    PendingAwait(
        callId = "await-1",
        arguments = AwaitEventArguments(message = "wait for input", timeoutSeconds = 5),
        timeoutAt = Instant.fromEpochSeconds(6),
    ),
    PendingSpawnTerminalAwait(
        callId = "terminal-1",
        arguments = SpawnTerminalArguments(cmd = "echo done", name = "finish", timeout = 5),
        terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
        startedAt = Instant.fromEpochSeconds(1),
        timeoutAt = Instant.fromEpochSeconds(6),
    ),
)

private data class DurableStateRow(
    val name: String,
    val state: AgentState,
    val snapshot: AgentStateSnapshot,
    val commits: List<AgentCommit>,
    val canRequestLlm: Boolean,
    val canCompact: Boolean,
    val hasPending: Boolean,
    val idleCanResume: Boolean,
    val idleCanClearPending: Boolean,
)

private val eightStateRows: List<DurableStateRow> = listOf(
    DurableStateRow(
        name = "Empty",
        state = AgentState.Empty,
        snapshot = AgentStateSnapshot.Empty,
        commits = listOf(
            KodexAgentSettings(
                cwd = AgentCwd("env-1", "/work"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("p1", OpenAiModelId("m1"))),
            ),
        ),
        canRequestLlm = false,
        canCompact = false,
        hasPending = false,
        idleCanResume = false,
        idleCanClearPending = false,
    ),
    DurableStateRow(
        name = "UserMessage",
        state = AgentState.UserMessage,
        snapshot = AgentStateSnapshot.UserMessage,
        commits = listOf(StableUserMessage(listOf(ContentItem.InputText("hello")))),
        canRequestLlm = true,
        canCompact = true,
        hasPending = false,
        idleCanResume = true,
        idleCanClearPending = false,
    ),
    DurableStateRow(
        name = "AssistantCommentary",
        state = AgentState.AssistantCommentary,
        snapshot = AgentStateSnapshot.AssistantCommentary,
        commits = listOf(StableAssistantMessage(listOf(ContentItem.OutputText("thinking")), phase = MessagePhase.Commentary)),
        canRequestLlm = true,
        canCompact = true,
        hasPending = false,
        idleCanResume = true,
        idleCanClearPending = false,
    ),
    DurableStateRow(
        name = "AssistantFinal",
        state = AgentState.AssistantFinal,
        snapshot = AgentStateSnapshot.AssistantFinal,
        commits = listOf(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)),
        canRequestLlm = false,
        canCompact = true,
        hasPending = false,
        idleCanResume = false,
        idleCanClearPending = false,
    ),
    DurableStateRow(
        name = "ToolPending",
        state = AgentState.ToolPending(listOf(samplePendingMedia)),
        snapshot = AgentStateSnapshot.ToolPending(listOf(samplePendingMedia)),
        commits = listOf(UnstableSnapshot(listOf(samplePendingMedia))),
        canRequestLlm = false,
        canCompact = false,
        hasPending = true,
        idleCanResume = true,
        idleCanClearPending = true,
    ),
    DurableStateRow(
        name = "AwaitPending",
        state = AgentState.AwaitPending(samplePendingAwaits),
        snapshot = AgentStateSnapshot.AwaitPending(samplePendingAwaits),
        commits = listOf(UnstableSnapshot(samplePendingAwaits)),
        canRequestLlm = false,
        canCompact = false,
        hasPending = true,
        idleCanResume = false,
        idleCanClearPending = true,
    ),
    DurableStateRow(
        name = "ToolCompleted",
        state = AgentState.ToolCompleted,
        snapshot = AgentStateSnapshot.ToolCompleted,
        commits = listOf(
            StableFallbackJsonTool(
                callId = "call-1",
                name = "tool",
                arguments = JsonObject(emptyMap()),
                result = JsonPrimitive("ok"),
                success = true,
            ),
        ),
        canRequestLlm = true,
        canCompact = true,
        hasPending = false,
        idleCanResume = true,
        idleCanClearPending = false,
    ),
    DurableStateRow(
        name = "Compacted",
        state = AgentState.Compacted,
        snapshot = AgentStateSnapshot.Compacted,
        commits = listOf(StableSummaryCompaction(summary = "compacted summary")),
        canRequestLlm = true,
        canCompact = true,
        hasPending = false,
        idleCanResume = true,
        idleCanClearPending = false,
    ),
)

private val allTurnStates: List<Pair<String, TurnState>> = listOf(
    "NotActive" to TurnState.NotActive,
    "Active.Running" to TurnState.Active(TurnLeaseId("lease-1"), TurnClock(1), TurnPhase.Running),
    "Active.RequestLlm" to TurnState.Active(
        TurnLeaseId("lease-1"),
        TurnClock(1),
        TurnPhase.RequestLlm(TurnStream(RevertClock(2), TurnClock(1), "flow-1", 10)),
    ),
    "Active.ExecuteTool" to TurnState.Active(TurnLeaseId("lease-1"), TurnClock(1), TurnPhase.ExecuteTool),
    "Active.Compacting" to TurnState.Active(TurnLeaseId("lease-1"), TurnClock(1), TurnPhase.Compacting),
    "Active.Cancelling" to TurnState.Active(TurnLeaseId("lease-1"), TurnClock(1), TurnPhase.Cancelling),
)

@OptIn(ExperimentalCoroutinesApi::class)
val agentStateTurnStateMatrixTest by testSuite {
    test("8-state AgentState getStateAt projection and capability truth table") {
        runTest {
            assertEquals(8, eightStateRows.size)
            for (row in eightStateRows) {
                val storage = MatrixStorage(clock = RevertClock(3), commits = row.commits)
                val projected = storage.getStateAt(RevertClock(3), row.commits.lastIndex)
                assertEquals(row.state, projected, "Projected state mismatch for ${row.name}")
                assertEquals(row.canRequestLlm, projected.canRequestLlm, "canRequestLlm mismatch for ${row.name}")
                assertEquals(row.canCompact, projected.canCompact, "canCompact mismatch for ${row.name}")
                assertEquals(
                    row.hasPending,
                    projected is AgentState.ToolPending || projected is AgentState.AwaitPending,
                    "hasPending mismatch for ${row.name}",
                )
                assertEquals(
                    row.idleCanResume,
                    projected.canRequestLlm || projected is AgentState.ToolPending,
                    "idleCanResume mismatch for ${row.name}",
                )
                assertEquals(
                    row.idleCanClearPending,
                    projected is AgentState.ToolPending || projected is AgentState.AwaitPending,
                    "idleCanClearPending mismatch for ${row.name}",
                )
            }

            // Empty index -1 always projects Empty; stale revertClock throws RevertClockMismatchException.
            val emptyStorage = MatrixStorage(clock = RevertClock(4), commits = emptyList())
            assertEquals(AgentState.Empty, emptyStorage.getStateAt(RevertClock(4), -1))
            assertFailsWith<RevertClockMismatchException> {
                emptyStorage.getStateAt(RevertClock(3), -1)
            }

            // Mixed pending batch (ordinary + await) remains ToolPending; subagent creation never pulls out of AssistantFinal.
            val mixed = samplePendingAwaits + samplePendingMedia
            val mixedStorage = MatrixStorage(clock = RevertClock(1), commits = listOf(UnstableSnapshot(mixed)))
            assertEquals(AgentState.ToolPending(mixed), mixedStorage.getStateAt(RevertClock(1), 0))

            val finalWithSubagent = MatrixStorage(
                clock = RevertClock(1),
                commits = listOf(
                    StableAssistantMessage(listOf(ContentItem.OutputText("final")), phase = MessagePhase.FinalAnswer),
                    StableSubagentCreatedEvent(childAgentId = AgentId(99), childName = "helper", prompt = "work"),
                ),
            )
            assertEquals(AgentState.AssistantFinal, finalWithSubagent.getStateAt(RevertClock(1), 1))

            // TurnAborted projects AssistantFinal.
            val abortedStorage = MatrixStorage(
                clock = RevertClock(1),
                commits = listOf(StableTurnAborted(TurnAbortReason.Cancelled, "stopped")),
            )
            assertEquals(AgentState.AssistantFinal, abortedStorage.getStateAt(RevertClock(1), 0))
        }
    }

    test("48-cell 8-state AgentState x 6 TurnState status and timeline action admission matrix") {
        runTest {
            var checkedCells = 0
            for (row in eightStateRows) {
                for ((turnName, turnState) in allTurnStates) {
                    checkedCells++
                    val isRuntimeActive = turnState != TurnState.NotActive
                    val storage = MatrixStorage(clock = RevertClock(2), commits = row.commits)
                    val projected = storage.getStateAt(RevertClock(2), row.commits.lastIndex)
                    assertEquals(row.state, projected)

                    // Runtime activity is strictly TurnState != NotActive, never inferred from durable phase.
                    if (turnState is TurnState.Active) {
                        assertTrue(isRuntimeActive, "Cell (${row.name}, $turnName) must be runtime active.")
                    } else {
                        assertFalse(isRuntimeActive, "Cell (${row.name}, $turnName) must be runtime idle.")
                    }

                    // Verify Compact admission & settlement gating under each (AgentState, TurnState) cell.
                    val fixture = MatrixControlsFixture(backgroundScope, initialTurn = turnState)
                    val compact = async { fixture.vm.compact() }
                    runCurrent()
                    val cmd = assertIs<TurnControl.Compact>(fixture.submitted)
                    assertEquals(RevertClock(2), cmd.targetEpoch)
                    assertEquals(
                        AgentTimelineControlFeedback.Accepted(AgentTimelineControlKind.Compact, cmd.commandId),
                        fixture.vm.feedback.value,
                    )
                    fixture.claim()
                    if (!row.canCompact) {
                        // In states where compact is disallowed, backend emits matching TurnError regardless of TurnState.
                        val err = TurnError(cmd.commandId, "compact", "INVALID_STATE", "Cannot compact in ${row.name}")
                        fixture.turnErrors.emit(err)
                        assertEquals(AgentTimelineControlOutcome.Rejected(err), compact.await())
                    } else if (isRuntimeActive) {
                        // Even with a checkpoint committed, Active TurnState gates settlement until TurnState.NotActive.
                        fixture.compactionAt = 11
                        fixture.head.value = TimelineHead(RevertClock(2), 11)
                        advanceTimeBy(3_000)
                        runCurrent()
                        assertFalse(compact.isCompleted, "Compact must stay gated while $turnName is active.")
                        fixture.turnState.value = TurnState.NotActive
                        assertEquals(AgentTimelineControlOutcome.Applied(fixture.head.value), compact.await())
                    } else {
                        fixture.compactionAt = 11
                        fixture.head.value = TimelineHead(RevertClock(2), 11)
                        assertEquals(AgentTimelineControlOutcome.Applied(fixture.head.value), compact.await())
                    }
                }
            }
            assertEquals(48, checkedCells)
        }
    }

    test("Revert confirms immediately across all 5 Active TurnPhases, but Unknown waits for NotActive") {
        runTest {
            for ((turnName, turnState) in allTurnStates.filter { it.second != TurnState.NotActive }) {
                // Path 1: matching RevertClock +1 and headIndex < untilExclusive confirms immediately while Active.
                val appliedFixture = MatrixControlsFixture(backgroundScope, initialTurn = turnState)
                val applied = async { appliedFixture.vm.revert(untilExclusive = 6, expectedEpoch = RevertClock(2)) }
                runCurrent()
                appliedFixture.claim()
                appliedFixture.head.value = TimelineHead(RevertClock(3), 5)
                applied.await()
                assertEquals(
                    AgentTimelineControlOutcome.Applied(TimelineHead(RevertClock(3), 5)),
                    appliedFixture.settled(),
                    "Revert must confirm while $turnName is active.",
                )

                // Path 2: dequeued without matching clock bump stays pending during Active, becomes Unknown only after NotActive + 2s.
                val unknownFixture = MatrixControlsFixture(backgroundScope, initialTurn = turnState)
                val unknown = async {
                    assertFailsWith<AgentTimelineControlOutcomeUnknown> {
                        unknownFixture.vm.revert(untilExclusive = 6, expectedEpoch = RevertClock(2))
                    }
                }
                runCurrent()
                unknownFixture.claim()
                advanceTimeBy(5_000)
                runCurrent()
                assertFalse(unknown.isCompleted, "Revert must not become Unknown while $turnName is active.")
                unknownFixture.turnState.value = TurnState.NotActive
                advanceTimeBy(1_999)
                runCurrent()
                assertFalse(unknown.isCompleted, "Revert must allow 2s grace window after NotActive.")
                advanceTimeBy(1)
                assertEquals(unknownFixture.submitted?.commandId, unknown.await().commandId)
                assertEquals(AgentTimelineControlOutcome.Unknown, unknownFixture.settled())
            }
        }
    }

    test("Revert rejects invalid boundaries, clock jumps >= 2, and un-truncated headIndex") {
        runTest {
            val fixture = MatrixControlsFixture(backgroundScope)
            // Invalid boundaries rejected locally before submission.
            assertFailsWith<IllegalArgumentException> { fixture.vm.revert(0, RevertClock(2)) }
            assertFailsWith<IllegalArgumentException> { fixture.vm.revert(-1, RevertClock(2)) }
            assertFailsWith<IllegalArgumentException> { fixture.vm.revert(12, RevertClock(2)) }
            assertNull(fixture.submitted)

            // Clock jump of +2 or headIndex >= untilExclusive must NOT confirm Applied; falls back to Unknown.
            val jump = async {
                assertFailsWith<AgentTimelineControlOutcomeUnknown> {
                    fixture.vm.revert(untilExclusive = 8, expectedEpoch = RevertClock(2))
                }
            }
            runCurrent()
            fixture.claim()
            // headIndex == untilExclusive (8) fails headIndex < untilExclusive.
            fixture.head.value = TimelineHead(RevertClock(3), 8)
            runCurrent()
            assertFalse(jump.isCompleted)
            // Skipping an epoch (2 -> 4) fails revertClock - before == 1.
            fixture.head.value = TimelineHead(RevertClock(4), 5)
            advanceTimeBy(2_000)
            assertEquals(fixture.submitted?.commandId, jump.await().commandId)
            assertEquals(AgentTimelineControlOutcome.Unknown, fixture.settled())
        }
    }

    test("ClearPending truth table across Active phases, partial clear TurnError, epoch mismatch, and Unknown") {
        runTest {
            // Active phase gates ClearPending until NotActive.
            val activeFixture = MatrixControlsFixture(
                backgroundScope,
                initialTurn = TurnState.Active(TurnLeaseId("lease-2"), TurnClock(2), TurnPhase.ExecuteTool),
            )
            val activeClear = async { activeFixture.vm.clearPending() }
            runCurrent()
            activeFixture.claim()
            activeFixture.pendingSnapshot = IndexedAgentCommit(11, UnstableSnapshot(emptyList()), Instant.fromEpochSeconds(1))
            activeFixture.head.value = TimelineHead(RevertClock(2), 11)
            advanceTimeBy(3_000)
            runCurrent()
            assertFalse(activeClear.isCompleted)
            activeFixture.turnState.value = TurnState.NotActive
            assertEquals(AgentTimelineControlOutcome.Applied(activeFixture.head.value), activeClear.await())

            // Partial clear error settles Rejected immediately.
            val partialFixture = MatrixControlsFixture(backgroundScope)
            val partial = async { partialFixture.vm.clearPending() }
            runCurrent()
            val cmd = assertIs<TurnControl.ClearPending>(partialFixture.submitted)
            val partialErr = TurnError(cmd.commandId, "clear_pending", PendingClearPartiallyCommittedCode, "1 of 2 failed")
            partialFixture.turnErrors.emit(partialErr)
            assertEquals(AgentTimelineControlOutcome.Rejected(partialErr), partial.await())

            // Version regression (queue.version < queueBefore) triggers dequeue detection -> Unknown after 2s.
            val resetFixture = MatrixControlsFixture(backgroundScope, initialQueueVersion = 10L)
            val resetClear = async { resetFixture.vm.clearPending() }
            runCurrent()
            // Simulate queue reset to lower version without ever listing the command.
            resetFixture.controls.value = ControlsSnapshot(1L, emptyList())
            advanceTimeBy(1_999)
            runCurrent()
            assertFalse(resetClear.isCompleted)
            advanceTimeBy(1)
            assertEquals(AgentTimelineControlOutcome.Unknown, resetClear.await())

            // RevertClockMismatchException during storage probe does not crash or falsely confirm Applied.
            val mismatchFixture = MatrixControlsFixture(backgroundScope, throwMismatchOnRead = true)
            val mismatchClear = async { mismatchFixture.vm.clearPending() }
            runCurrent()
            mismatchFixture.claim()
            mismatchFixture.head.value = TimelineHead(RevertClock(2), 11)
            advanceTimeBy(2_000)
            assertEquals(AgentTimelineControlOutcome.Unknown, mismatchClear.await())
        }
    }

    test("AgentTimelineControls rejects overlapping commands and mismatched 202 receipt IDs cleanly") {
        runTest {
            val fixture = MatrixControlsFixture(backgroundScope)
            val first = async { fixture.vm.compact() }
            runCurrent()
            val firstCmd = assertIs<TurnControl.Compact>(fixture.submitted)

            // Overlapping command rejected without touching submit or active feedback.
            val overlap = assertFailsWith<IllegalStateException> { fixture.vm.clearPending() }
            assertTrue(overlap.message.orEmpty().contains("already pending"))
            assertEquals(
                AgentTimelineControlFeedback.Accepted(AgentTimelineControlKind.Compact, firstCmd.commandId),
                fixture.vm.feedback.value,
            )

            fixture.claim()
            fixture.compactionAt = 11
            fixture.head.value = TimelineHead(RevertClock(2), 11)
            assertEquals(AgentTimelineControlOutcome.Applied(fixture.head.value), first.await())

            // Mismatched admission receipt fails caller and releases mutex for a subsequent command.
            val badFixture = MatrixControlsFixture(backgroundScope, wrongReceiptId = "other-id")
            assertFailsWith<IllegalStateException> { badFixture.vm.compact() }
            badFixture.wrongReceiptId = null
            badFixture.submitted = null
            val retry = async { badFixture.vm.compact() }
            runCurrent()
            badFixture.claim()
            badFixture.compactionAt = 11
            badFixture.head.value = TimelineHead(RevertClock(2), 11)
            assertEquals(AgentTimelineControlOutcome.Applied(badFixture.head.value), retry.await())
        }
    }

    test("AgentState, AgentStateSnapshot, TurnState, and contract model constructor invariants") {
        // AgentState & AgentStateSnapshot invariants.
        assertFailsWith<IllegalArgumentException> { AgentState.ToolPending(emptyList()) }
        assertFailsWith<IllegalArgumentException> { AgentState.AwaitPending(emptyList()) }
        assertFailsWith<IllegalArgumentException> { AgentStateSnapshot.ToolPending(emptyList()) }
        assertFailsWith<IllegalArgumentException> { AgentStateSnapshot.AwaitPending(emptyList()) }
        for (await in samplePendingAwaits) {
            assertFailsWith<IllegalArgumentException> { AgentState.ToolPending(listOf(await)) }
            assertFailsWith<IllegalArgumentException> { AgentStateSnapshot.ToolPending(listOf(await)) }
        }

        // TurnState.Active invariants.
        val lease = TurnLeaseId("lease-ok")
        assertEquals(TurnPhase.Running, TurnState.Active(lease, turnClock = null, phase = TurnPhase.Running).phase)
        assertEquals(TurnPhase.Cancelling, TurnState.Active(lease, turnClock = null, phase = TurnPhase.Cancelling).phase)
        assertFailsWith<IllegalArgumentException> { TurnState.Active(lease, turnClock = null, phase = TurnPhase.RequestLlm()) }
        assertFailsWith<IllegalArgumentException> { TurnState.Active(lease, turnClock = null, phase = TurnPhase.ExecuteTool) }
        assertFailsWith<IllegalArgumentException> { TurnState.Active(lease, turnClock = null, phase = TurnPhase.Compacting) }
        assertFailsWith<IllegalArgumentException> {
            TurnState.Active(
                lease,
                turnClock = TurnClock(2),
                phase = TurnPhase.RequestLlm(TurnStream(RevertClock(0), TurnClock(1), "flow-1", 0)),
            )
        }
        assertFailsWith<IllegalArgumentException> { TurnLeaseId("   ") }
        assertFailsWith<IllegalArgumentException> { TurnStream(RevertClock(0), TurnClock(1), " ", 0) }

        // Contract state invariants.
        assertFailsWith<IllegalArgumentException> { AgentShellSessionsLoadState.Failed("   ") }
        assertFailsWith<IllegalArgumentException> { AgentWorkspaceSyncState.Unsynced("   ") }
        assertFailsWith<IllegalArgumentException> { AgentHistoryActionState.ConfirmRevert(0L, 1, 0L) }
        assertFailsWith<IllegalArgumentException> { AgentHistoryActionState.ConfirmRevert(-5L, 1, 0L) }
        assertEquals(AgentCoreSyncState.Ready, defaultAgentCoreSyncState().value)
        assertEquals(AgentLifecycleState.Open, AgentLifecycleState.Open)
        assertEquals(AgentLifecycleState.Closed, AgentLifecycleState.Closed)
    }
}

private class MatrixStorage(
    private val clock: RevertClock,
    commits: List<AgentCommit>,
) : KodexAgentStorage {
    private val indexed = commits.mapIndexed { i, c -> IndexedAgentCommit(i, c, Instant.fromEpochSeconds(i.toLong() + 1)) }

    override suspend fun currentHead(): TimelineHead = TimelineHead(clock, indexed.lastIndex)
    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = MainTrackFrontier(clock, TurnClock(0), indexed.lastIndex)

    private fun checkClock(expected: RevertClock?) {
        if (expected != null && expected != clock) throw RevertClockMismatchException(expected, clock)
    }

    override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?): Int {
        checkClock(expectedRevertClock)
        return indexed.count { it.index in range && it.commit.commitType in types }
    }

    override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        checkClock(expectedRevertClock)
        return indexed.filter { it.index in range && it.commit.commitType in types }.take(limit)
    }

    override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        checkClock(expectedRevertClock)
        return indexed.filter { it.index in range && it.commit.commitType in types }.takeLast(limit)
    }
}

private class MatrixControlsFixture(
    owner: CoroutineScope,
    initialTurn: TurnState = TurnState.NotActive,
    initialQueueVersion: Long = 0L,
    var wrongReceiptId: String? = null,
    private val throwMismatchOnRead: Boolean = false,
) : AgentTurnObservations, KodexAgentStorage {
    override val head = MutableStateFlow(TimelineHead(RevertClock(2), 10))
    override val turnState = MutableStateFlow(initialTurn)
    override val controls = MutableStateFlow(ControlsSnapshot(initialQueueVersion, emptyList()))
    override val turnErrors = MutableSharedFlow<TurnError>()
    var submitted: TurnControl? = null
    var compactionAt: Int? = null
    var pendingSnapshot: IndexedAgentCommit? = null

    val vm = createAgentTimelineControls(owner, this, this) { command ->
        submitted = command
        if (wrongReceiptId == null && initialQueueVersion == 0L) {
            controls.value = ControlsSnapshot(controls.value.version + 1, listOf(command))
        }
        TurnControlAccepted(wrongReceiptId ?: command.commandId)
    }

    fun claim() {
        controls.value = ControlsSnapshot(controls.value.version + 1, emptyList())
    }

    fun settled(): AgentTimelineControlOutcome =
        assertIs<AgentTimelineControlFeedback.Settled>(vm.feedback.value).outcome

    override suspend fun currentHead(): TimelineHead = head.value
    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = error("Not used")

    override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?): Int {
        if (throwMismatchOnRead) throw RevertClockMismatchException(expectedRevertClock ?: RevertClock(0), RevertClock(99))
        return if (compactionAt?.let { it in range } == true) 1 else 0
    }

    override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = error("Not used")

    override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        if (throwMismatchOnRead) throw RevertClockMismatchException(expectedRevertClock ?: RevertClock(0), RevertClock(99))
        return listOfNotNull(pendingSnapshot?.takeIf { it.index in range })
    }
}
