@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentturn.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlInterruptMode
import io.github.stream29.kodex.agentturn.contract.TurnControlReply
import io.github.stream29.kodex.agentturn.contract.TurnHasPendingControlsException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnNotLatestException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStateMismatchException
import io.github.stream29.kodex.agentturn.contract.TurnSteeredException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStreamingType
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

private fun assertEq(expected: Any?, actual: Any?, label: String = "") {
    if (expected != actual) {
        val prefix = if (label.isNotEmpty()) "$label: " else ""
        throw AssertionError("${prefix}expected <$expected> but was <$actual>")
    }
}

private fun assertTrueCheck(condition: Boolean, message: String) {
    if (!condition) throw AssertionError(message)
}

private suspend inline fun <reified T : Throwable> assertThrows(
    label: String = "",
    block: () -> Unit,
): T {
    try {
        block()
    } catch (e: Throwable) {
        if (e is T) return e
        throw AssertionError("$label: expected ${T::class.simpleName} but caught ${e::class.simpleName}: ${e.message}", e)
    }
    throw AssertionError("$label: expected ${T::class.simpleName} but nothing was thrown")
}

private fun userSteer(cmdId: String, text: String, targetEpoch: Long? = null): TurnControl.Steer =
    TurnControl.Steer(
        commandId = cmdId,
        targetEpoch = targetEpoch,
        events = listOf(StableUserMessage(content = listOf(ContentItem.InputText(text)))),
    )

public actual object TurnStoreContractTests {
    public actual suspend fun testStartTurnAndHeartbeat(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    ) {
        val agent = AgentId(101)
        assertEq(TurnState.NotActive, store.getTurnState(agent), "initial state")
        assertThrows<TurnInvalidException>("checkTurn when idle") {
            store.checkTurn(agent, "turn-1")
        }

        val initial = TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 0)
        val lease1 = store.startTurn(agent, "turn-1", initial)
        assertEq("turn-1", lease1.turnId, "lease turnId")
        assertEq(initial, store.getTurnState(agent), "state after start")
        assertEq(initial, store.checkTurn(agent, "turn-1"), "checkTurn owner")

        assertThrows<TurnAlreadyActiveException>("duplicate startTurn") {
            store.startTurn(agent, "turn-2", initial)
        }
        assertThrows<TurnInvalidException>("checkTurn wrong turnId") {
            store.checkTurn(agent, "turn-2")
        }
        assertThrows<TurnInvalidException>("heartbeat wrong turnId") {
            store.heartbeatTurn(agent, "turn-2")
        }

        advanceMs(1_000L)
        val lease2 = store.heartbeatTurn(agent, "turn-1")
        assertEq("turn-1", lease2.turnId, "heartbeat turnId")
        assertTrueCheck(
            lease2.deadlineEpochMs > lease1.deadlineEpochMs,
            "heartbeat should advance deadline (${lease2.deadlineEpochMs} > ${lease1.deadlineEpochMs})",
        )

        store.finishTurn(agent, "turn-1", force = false)
        assertEq(TurnState.NotActive, store.getTurnState(agent), "state after finish")
        assertThrows<TurnInvalidException>("heartbeat after finish") {
            store.heartbeatTurn(agent, "turn-1")
        }
    }

    public actual suspend fun testTransitionTurnStateCas(store: TurnStore) {
        val agent = AgentId(102)
        val turnId = "turn-cas"
        store.startTurn(agent, turnId, TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 3))

        assertThrows<TurnInvalidException>("wrong turnId") {
            store.transitionTurnState(
                agent,
                "other-turn",
                TurnState.KIND_REQUEST_LLM_STREAMING,
                TurnState.ExecuteTool.Dispatched(epoch = 1L, latestIndex = 4),
            )
        }

        assertThrows<TurnStateMismatchException>("wrong expectedKind") {
            store.transitionTurnState(
                agent,
                turnId,
                TurnState.KIND_EXECUTE_TOOL_DISPATCHED,
                TurnState.ExecuteTool.Executing(epoch = 1L, latestIndex = 4),
            )
        }

        // Valid transition chain
        store.transitionTurnState(
            agent,
            turnId,
            TurnState.KIND_REQUEST_LLM_STREAMING,
            TurnState.ExecuteTool.Dispatched(epoch = 1L, latestIndex = 4),
        )
        assertEq(TurnState.ExecuteTool.Dispatched(epoch = 1L, latestIndex = 4), store.getTurnState(agent))

        store.transitionTurnState(
            agent,
            turnId,
            TurnState.KIND_EXECUTE_TOOL_DISPATCHED,
            TurnState.ExecuteTool.Executing(epoch = 1L, latestIndex = 4),
        )
        assertEq(TurnState.ExecuteTool.Executing(epoch = 1L, latestIndex = 4), store.getTurnState(agent))

        store.transitionTurnState(
            agent,
            turnId,
            TurnState.KIND_EXECUTE_TOOL_EXECUTING,
            TurnState.Compacting.Running(epoch = 1L, latestIndex = 5),
        )
        assertEq(TurnState.Compacting.Running(epoch = 1L, latestIndex = 5), store.getTurnState(agent))

        // Back to Streaming, then steer interrupts it
        store.transitionTurnState(
            agent,
            turnId,
            TurnState.KIND_COMPACTING_RUNNING,
            TurnState.RequestLlm.Streaming(epoch = 2L, latestIndex = 6),
        )
        store.enqueueControl(agent, userSteer("cmd-s1", "wait"), TurnControlInterruptMode.Steer)
        assertEq(TurnState.RequestLlm.Steered(epoch = 2L, latestIndex = 6), store.getTurnState(agent))

        // Transition expecting Streaming must throw TurnSteeredException
        assertThrows<TurnSteeredException>("transition from Steered with expectedKind") {
            store.transitionTurnState(
                agent,
                turnId,
                TurnState.KIND_REQUEST_LLM_STREAMING,
                TurnState.ExecuteTool.Dispatched(epoch = 2L, latestIndex = 7),
            )
        }

        // Unconditional transition (expectedKind = null) from Steered succeeds
        store.transitionTurnState(
            agent,
            turnId,
            expectedKind = null,
            nextState = TurnState.RequestLlm.Streaming(epoch = 2L, latestIndex = 7),
        )
        assertEq(TurnState.RequestLlm.Streaming(epoch = 2L, latestIndex = 7), store.getTurnState(agent))

        // Cancel prevents ALL further transitions (even with expectedKind = null)
        assertTrueCheck(store.signalCancel(agent), "signalCancel should succeed")
        assertThrows<TurnCancellingException>("transition while cancelling with expectedKind") {
            store.transitionTurnState(
                agent,
                turnId,
                TurnState.KIND_REQUEST_LLM_CANCELLING,
                TurnState.RequestLlm.Streaming(epoch = 2L, latestIndex = 8),
            )
        }
        assertThrows<TurnCancellingException>("transition while cancelling with null expectedKind") {
            store.transitionTurnState(
                agent,
                turnId,
                expectedKind = null,
                nextState = TurnState.ExecuteTool.Dispatched(epoch = 2L, latestIndex = 8),
            )
        }

        store.finishTurn(agent, turnId, force = true)
    }

    public actual suspend fun testStreamingReplayAndInvalidation(store: TurnStore) : Unit = coroutineScope {
        val agent = AgentId(103)
        val turnId = "turn-stream"
        store.startTurn(agent, turnId, TurnState.ExecuteTool.Executing(epoch = 1L, latestIndex = 0))

        // openStreaming requires RequestLlm.Streaming
        assertThrows<TurnStateMismatchException>("openStreaming from Executing") {
            store.openStreaming(agent, turnId, epoch = 1L, latestIndex = 0, TurnStreamingType.AssistantMessage)
        }

        store.transitionTurnState(
            agent,
            turnId,
            TurnState.KIND_EXECUTE_TOOL_EXECUTING,
            TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 1),
        )

        val flow1 = store.openStreaming(agent, turnId, epoch = 1L, latestIndex = 2, TurnStreamingType.AssistantMessage)
        assertTrueCheck(flow1.isNotBlank(), "flow1 should be non-blank")
        assertEq(
            TurnState.RequestLlm.Streaming(
                epoch = 1L,
                latestIndex = 2,
                streamingType = TurnStreamingType.AssistantMessage,
                flowId = flow1,
            ),
            store.getTurnState(agent),
            "state after openStreaming",
        )

        // Append two chunks BEFORE subscriber attaches (tests replay from 0-0), plus empty no-op chunk
        store.appendStreamChunk(agent, turnId, flow1, "hello ")
        store.appendStreamChunk(agent, turnId, flow1, "")
        store.appendStreamChunk(agent, turnId, flow1, "world")

        val received = mutableListOf<String>()
        val replayedTwo = CompletableDeferred<Unit>()
        val receivedThree = CompletableDeferred<Unit>()
        val subscriber = async {
            store.subscribeStreamChunks(agent, flow1).collect { chunk ->
                received.add(chunk)
                if (received.size >= 2) replayedTwo.complete(Unit)
                if (received.size >= 3) receivedThree.complete(Unit)
            }
        }

        withTimeout(5.seconds) { replayedTwo.await() }
        assertEq(listOf("hello ", "world"), received.toList(), "replayed chunks")

        // Live chunk while subscribed
        store.appendStreamChunk(agent, turnId, flow1, "!")
        withTimeout(5.seconds) { receivedThree.await() }
        assertEq(listOf("hello ", "world", "!"), received.toList(), "replayed + live chunks")

        // Opening a second stream invalidates flow1 -> subscriber must terminate promptly
        val flow2 = store.openStreaming(agent, turnId, epoch = 1L, latestIndex = 3, TurnStreamingType.Reasoning)
        assertTrueCheck(flow2 != flow1, "flow2 must differ from flow1")
        withTimeout(5.seconds) { subscriber.await() }

        // Appending to superseded flow1 throws TurnNotLatestException
        assertThrows<TurnNotLatestException>("append to old flow1") {
            store.appendStreamChunk(agent, turnId, flow1, "late")
        }
        // Wrong turnId throws TurnInvalidException
        assertThrows<TurnInvalidException>("append with wrong turnId") {
            store.appendStreamChunk(agent, "wrong-turn", flow2, "nope")
        }
        // Subscribing to already-inactive flow1 completes immediately with empty list
        val staleChunks = withTimeout(5.seconds) {
            store.subscribeStreamChunks(agent, flow1).toList()
        }
        assertEq(emptyList<String>(), staleChunks, "stale flow subscription")

        // Active flow2 invalidated by steer
        store.appendStreamChunk(agent, turnId, flow2, "thinking...")
        val flow2Ready = CompletableDeferred<Unit>()
        val flow2Sub = async {
            val items = mutableListOf<String>()
            store.subscribeStreamChunks(agent, flow2).collect {
                items.add(it)
                flow2Ready.complete(Unit)
            }
            items
        }
        withTimeout(5.seconds) { flow2Ready.await() }
        store.enqueueControl(agent, userSteer("cmd-s", "redirect"), TurnControlInterruptMode.Steer)
        val flow2Chunks = withTimeout(5.seconds) { flow2Sub.await() }
        assertEq(listOf("thinking..."), flow2Chunks, "flow2 chunks before steer")

        assertThrows<TurnSteeredException>("append after steer") {
            store.appendStreamChunk(agent, turnId, flow2, "more")
        }
        assertThrows<TurnSteeredException>("openStreaming while steered") {
            store.openStreaming(agent, turnId, epoch = 1L, latestIndex = 4, TurnStreamingType.ToolCall)
        }

        // Transition back to Streaming, open flow3, then cancel
        store.transitionTurnState(agent, turnId, null, TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 4))
        val flow3 = store.openStreaming(agent, turnId, epoch = 1L, latestIndex = 4, TurnStreamingType.ToolCall)
        assertTrueCheck(store.signalCancel(agent), "cancel during flow3")
        assertThrows<TurnCancellingException>("append after cancel") {
            store.appendStreamChunk(agent, turnId, flow3, "after cancel")
        }
        assertThrows<TurnCancellingException>("openStreaming after cancel") {
            store.openStreaming(agent, turnId, epoch = 1L, latestIndex = 4, TurnStreamingType.Unknown)
        }

        store.finishTurn(agent, turnId, force = true)
    }

    public actual suspend fun testEnqueueControlInterruptModesAndSubscriptions(store: TurnStore) : Unit = coroutineScope {
        val agent = AgentId(104)
        val turnId = "turn-ctrl"
        store.startTurn(agent, turnId, TurnState.RequestLlm.Streaming(epoch = 3L, latestIndex = 9))
        val flowId = store.openStreaming(agent, turnId, epoch = 3L, latestIndex = 9, TurnStreamingType.AgentMessage)

        val stateSnapshots = mutableListOf<TurnState>()
        val stateSubscribed = CompletableDeferred<Unit>()
        val sawSteered = CompletableDeferred<Unit>()
        val sawCancelling = CompletableDeferred<Unit>()
        val stateJob = launch {
            store.subscribeTurnState(agent).collect { state ->
                stateSnapshots.add(state)
                if (stateSnapshots.size == 1) stateSubscribed.complete(Unit)
                if (state is TurnState.RequestLlm.Steered) sawSteered.complete(Unit)
                if (state is TurnState.ExecuteTool.Cancelling) sawCancelling.complete(Unit)
            }
        }

        val controlCountOne = CompletableDeferred<Unit>()
        val controlCountTwo = CompletableDeferred<Unit>()
        val controlsSubscribed = CompletableDeferred<Unit>()
        val controlsJob = launch {
            store.subscribeControls(agent).collect { list ->
                if (list.isEmpty()) controlsSubscribed.complete(Unit)
                if (list.size == 1) controlCountOne.complete(Unit)
                if (list.size >= 2) controlCountTwo.complete(Unit)
            }
        }

        val steerEventsSeen = CompletableDeferred<List<Any>>()
        val steersJob = launch {
            store.subscribePendingSteers(agent).collect { steers ->
                if (steers.size == 2) steerEventsSeen.complete(steers)
            }
        }

        try {
            withTimeout(5.seconds) {
                stateSubscribed.await()
                controlsSubscribed.await()
            }
            assertEq(
                TurnState.RequestLlm.Streaming(
                    epoch = 3L,
                    latestIndex = 9,
                    streamingType = TurnStreamingType.AgentMessage,
                    flowId = flowId,
                ),
                stateSnapshots.first(),
                "initial subscribed state",
            )

            // Enqueue with InterruptNone: does NOT interrupt active streaming
            val resumeCmd = TurnControl.Resume(commandId = "cmd-resume-1")
            store.enqueueControl(agent, resumeCmd, TurnControlInterruptMode.None)
            withTimeout(5.seconds) { controlCountOne.await() }
            assertTrueCheck(store.getTurnState(agent) is TurnState.RequestLlm.Streaming, "InterruptNone keeps streaming")

            // Enqueue Steer with InterruptSteer: transitions Streaming -> Steered preserving epoch & latestIndex
            val steer1 = userSteer("cmd-steer-1", "first steer", targetEpoch = 3L)
            store.enqueueControl(agent, steer1, TurnControlInterruptMode.Steer)
            withTimeout(5.seconds) {
                sawSteered.await()
                controlCountTwo.await()
            }
            assertEq(TurnState.RequestLlm.Steered(epoch = 3L, latestIndex = 9), store.getTurnState(agent))

            // Transition to ExecuteTool.Executing; InterruptSteer must NOT change Executing state
            store.transitionTurnState(agent, turnId, null, TurnState.ExecuteTool.Executing(epoch = 3L, latestIndex = 10))
            val steer2 = userSteer("cmd-steer-2", "second steer", targetEpoch = 3L)
            store.enqueueControl(agent, steer2, TurnControlInterruptMode.Steer)
            assertEq(TurnState.ExecuteTool.Executing(epoch = 3L, latestIndex = 10), store.getTurnState(agent))

            val pendingSteers = store.listPendingSteers(agent)
            assertEq(2, pendingSteers.size, "listPendingSteers count")
            val observedSteers = withTimeout(5.seconds) { steerEventsSeen.await() }
            assertEq(pendingSteers, observedSteers, "subscribePendingSteers matches listPendingSteers")

            // Enqueue with InterruptCancel transitions Executing -> ExecuteTool.Cancelling
            store.enqueueControl(agent, TurnControl.ClearPending(commandId = "cmd-clear"), TurnControlInterruptMode.Cancel)
            withTimeout(5.seconds) { sawCancelling.await() }
            assertEq(TurnState.ExecuteTool.Cancelling(epoch = 3L, latestIndex = 10), store.getTurnState(agent))
        } finally {
            stateJob.cancel()
            controlsJob.cancel()
            steersJob.cancel()
            store.finishTurn(agent, turnId, force = true)
            store.clearControls(agent)
        }
    }

    public actual suspend fun testEnqueueControlIfIdle(store: TurnStore) {
        val agent = AgentId(105)
        store.startTurn(agent, "turn-busy", TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 0))

        val rejected = store.enqueueControlIfIdle(agent, TurnControl.Resume(commandId = "cmd-idle-1"))
        assertEq(false, rejected, "enqueueControlIfIdle while active")
        assertEq(false, store.hasPendingControls(agent), "no control pushed while active")

        store.finishTurn(agent, "turn-busy", force = false)

        val accepted = store.enqueueControlIfIdle(agent, TurnControl.Resume(commandId = "cmd-idle-2"))
        assertEq(true, accepted, "enqueueControlIfIdle while idle")
        assertEq(true, store.hasPendingControls(agent), "control pushed while idle")
        assertEq("cmd-idle-2", store.peekControl(agent)?.control?.commandId)

        store.clearControls(agent)
    }

    public actual suspend fun testSignalCancelAcrossStates(store: TurnStore) {
        val agent = AgentId(106)
        assertEq(false, store.signalCancel(agent), "signalCancel when NotActive")

        val transitions = listOf(
            TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 1) to TurnState.RequestLlm.Cancelling(epoch = 1L, latestIndex = 1),
            TurnState.RequestLlm.Steered(epoch = 1L, latestIndex = 2) to TurnState.RequestLlm.Cancelling(epoch = 1L, latestIndex = 2),
            TurnState.ExecuteTool.Dispatched(epoch = 2L, latestIndex = 3) to TurnState.ExecuteTool.Cancelling(epoch = 2L, latestIndex = 3),
            TurnState.ExecuteTool.Executing(epoch = 2L, latestIndex = 4) to TurnState.ExecuteTool.Cancelling(epoch = 2L, latestIndex = 4),
            TurnState.Compacting.Running(epoch = 3L, latestIndex = 5) to TurnState.Compacting.Cancelling(epoch = 3L, latestIndex = 5),
        )

        for ((idx, pair) in transitions.withIndex()) {
            val (startState, expectedCancelState) = pair
            val turnId = "turn-cancel-$idx"
            store.startTurn(agent, turnId, startState)
            assertEq(true, store.signalCancel(agent), "first signalCancel from ${startState.stateKind}")
            assertEq(expectedCancelState, store.getTurnState(agent), "state after signalCancel from ${startState.stateKind}")
            assertEq(false, store.signalCancel(agent), "second signalCancel is no-op")
            assertEq(false, store.hasPendingControls(agent), "signalCancel bypasses queue")
            store.finishTurn(agent, turnId, force = false)
        }
    }

    public actual suspend fun testFinishTurnAndPendingControlsGuard(store: TurnStore) : Unit = coroutineScope {
        val agent = AgentId(107)
        val turnId = "turn-finish"
        store.startTurn(agent, turnId, TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 0))
        val raw = store.enqueueControl(agent, TurnControl.Resume("cmd-pending"), TurnControlInterruptMode.None)

        assertThrows<TurnInvalidException>("finishTurn wrong turnId") {
            store.finishTurn(agent, "wrong-turn", force = false)
        }
        assertThrows<TurnHasPendingControlsException>("finishTurn non-force with pending controls") {
            store.finishTurn(agent, turnId, force = false)
        }
        assertTrueCheck(store.getTurnState(agent).isActive, "turn remains active after TurnHasPendingControlsException")

        // Ack pending control, then finishTurn(force = false) succeeds and notifies NotActive
        assertEq(true, store.ackControlHead(agent, raw), "ack head")
        val initialSeen = CompletableDeferred<Unit>()
        val notActiveSeen = CompletableDeferred<Unit>()
        val subJob = launch {
            store.subscribeTurnState(agent).collect { state ->
                if (state.isActive) {
                    initialSeen.complete(Unit)
                } else if (initialSeen.isCompleted) {
                    notActiveSeen.complete(Unit)
                }
            }
        }
        try {
            withTimeout(5.seconds) { initialSeen.await() }
            store.finishTurn(agent, turnId, force = false)
            withTimeout(5.seconds) { notActiveSeen.await() }
            assertEq(TurnState.NotActive, store.getTurnState(agent))
        } finally {
            subJob.cancel()
        }

        // Force finish succeeds even when controls exist and keeps queued controls intact
        store.startTurn(agent, "turn-force", TurnState.RequestLlm.Streaming(epoch = 2L, latestIndex = 0))
        store.enqueueControl(agent, TurnControl.Compact("cmd-keep"), TurnControlInterruptMode.None)
        store.finishTurn(agent, "turn-force", force = true)
        assertEq(TurnState.NotActive, store.getTurnState(agent))
        assertEq(true, store.hasPendingControls(agent), "force finish preserves queued controls")
        assertEq("cmd-keep", store.peekControl(agent)?.control?.commandId)
        store.clearControls(agent)
    }

    public actual suspend fun testControlQueueAckRemoveBatchPruneClear(store: TurnStore) {
        val agent = AgentId(108)
        assertEq(null, store.peekControl(agent))
        assertEq(emptyList<Any>(), store.listControls(agent))
        assertEq(false, store.hasPendingControls(agent))

        val r0 = store.enqueueControl(agent, TurnControl.Resume("c0", targetEpoch = 0L))
        val r1 = store.enqueueControl(agent, userSteer("c1", "s1", targetEpoch = 1L))
        val r2 = store.enqueueControl(agent, TurnControl.Compact("c2", targetEpoch = null))
        val r3 = store.enqueueControl(agent, userSteer("c3", "s3", targetEpoch = 2L))
        val r4 = store.enqueueControl(agent, userSteer("c4", "s4", targetEpoch = 5L))
        val r5 = store.enqueueControl(agent, TurnControl.CompleteAwait("c5", targetEpoch = 3L, callId = "call-1", reason = "done"))

        assertEq(true, store.hasPendingControls(agent))
        assertEq(r0, store.peekControl(agent)?.raw)
        assertEq(listOf("c0", "c1", "c2", "c3", "c4", "c5"), store.listControls(agent).map { it.control.commandId })

        // ackControlHead mismatch -> false; match -> true
        assertEq(false, store.ackControlHead(agent, r1), "ack mismatch")
        assertEq(true, store.ackControlHead(agent, r0), "ack match")
        assertEq("c1", store.peekControl(agent)?.control?.commandId)

        // removeControlMatching middle item
        assertEq(false, store.removeControlMatching(agent, "{\"nonexistent\":true}"), "remove nonexistent")
        assertEq(true, store.removeControlMatching(agent, r3), "remove r3")
        assertEq(listOf("c1", "c2", "c4", "c5"), store.listControls(agent).map { it.control.commandId })

        // pruneControls(maxEpoch = 3L): drops c1 (epoch 1) and c5 (epoch 3), keeps c2 (null) and c4 (epoch 5)
        val pruned = store.pruneControls(agent, maxEpoch = 3L)
        assertEq(listOf("c1", "c5"), pruned.map { it.control.commandId }, "pruned controls")
        assertEq(listOf("c2", "c4"), store.listControls(agent).map { it.control.commandId }, "remaining after prune")

        // Prune again with same epoch -> empty
        assertEq(emptyList<Any>(), store.pruneControls(agent, maxEpoch = 3L))

        // Add duplicate raw entries and test removeControlsBatch removes one occurrence per target
        val dup1 = store.enqueueControl(agent, TurnControl.ClearPending("dup-cmd", targetEpoch = 6L))
        val dup2 = store.enqueueControl(agent, TurnControl.ClearPending("dup-cmd", targetEpoch = 6L))
        assertEq(dup1, dup2, "identical commands serialize identically")
        assertEq(0, store.removeControlsBatch(agent, emptyList()), "empty batch")
        val removedCount = store.removeControlsBatch(agent, listOf(r2, dup1, "{\"missing\":1}"))
        assertEq(2, removedCount, "batch removed count")
        assertEq(listOf("c4", "dup-cmd"), store.listControls(agent).map { it.control.commandId }, "one dup remains")

        // clearControls drains remainder
        val cleared = store.clearControls(agent)
        assertEq(listOf("c4", "dup-cmd"), cleared.map { it.control.commandId })
        assertEq(false, store.hasPendingControls(agent))
        assertEq(emptyList<Any>(), store.clearControls(agent))
    }

    public actual suspend fun testWatchdogClaimAndConditionalRemove(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    ) : Unit = coroutineScope {
        val agentA = AgentId(109)
        val agentB = AgentId(110)

        store.startTurn(agentA, "turn-a", TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 0))
        store.startTurn(agentB, "turn-b", TurnState.ExecuteTool.Executing(epoch = 1L, latestIndex = 0))

        // Not yet expired
        assertEq(emptyList<WatchdogEntry>(), store.claimExpiredWatchdog(limit = 64), "none expired yet")

        val activeObserved = CompletableDeferred<Unit>()
        val evictedNotActive = CompletableDeferred<Unit>()
        val subJob = launch {
            store.subscribeTurnState(agentA).collect { state ->
                if (state.isActive) {
                    activeObserved.complete(Unit)
                } else if (activeObserved.isCompleted) {
                    evictedNotActive.complete(Unit)
                }
            }
        }

        try {
            withTimeout(5.seconds) { activeObserved.await() }

            // Advance past leaseTtlMs (tests configure small leaseTtlMs or virtual clock)
            advanceMs(6_000L)

            // Claim with limit = 1 returns 1 entry first, then next call returns the 2nd
            val firstBatch = store.claimExpiredWatchdog(limit = 1)
            assertEq(1, firstBatch.size, "limit=1 claim")
            val secondBatch = store.claimExpiredWatchdog(limit = 64)
            assertEq(1, secondBatch.size, "remaining claim")
            val claimedAll = firstBatch + secondBatch
            assertEq(setOf(agentA, agentB), claimedAll.map { it.agentId }.toSet())

            // Re-claiming immediately returns empty (scores pushed forward by claimTtlMs)
            assertEq(emptyList<WatchdogEntry>(), store.claimExpiredWatchdog(limit = 64))

            // Evicted turns are now NotActive and published NotActive to subscribers
            withTimeout(5.seconds) { evictedNotActive.await() }
            assertEq(TurnState.NotActive, store.getTurnState(agentA))
            assertEq(TurnState.NotActive, store.getTurnState(agentB))

            val entryA = claimedAll.first { it.agentId == agentA }
            val entryB = claimedAll.first { it.agentId == agentB }

            // Wrong deadline token fails conditional remove
            assertEq(
                false,
                store.removeWatchdogIfClaimed(entryA.copy(expectedDeadlineMs = entryA.expectedDeadlineMs - 1L)),
                "wrong expectedDeadlineMs",
            )
            // Correct deadline token when idle succeeds
            assertEq(true, store.removeWatchdogIfClaimed(entryA), "valid removeWatchdogIfClaimed")
            // Already removed -> false
            assertEq(false, store.removeWatchdogIfClaimed(entryA), "duplicate removeWatchdogIfClaimed")

            // If a new turn started for agentB, removeWatchdogIfClaimed must return false and preserve new turn
            store.startTurn(agentB, "turn-b-new", TurnState.RequestLlm.Streaming(epoch = 2L, latestIndex = 0))
            assertEq(false, store.removeWatchdogIfClaimed(entryB), "must not remove active turn's watchdog")
            assertEq(TurnState.RequestLlm.Streaming(epoch = 2L, latestIndex = 0), store.checkTurn(agentB, "turn-b-new"))

            store.finishTurn(agentB, "turn-b-new", force = false)
        } finally {
            subJob.cancel()
        }
    }

    public actual suspend fun testCommandReplyBeforeAndAfterAwait(store: TurnStore) : Unit = coroutineScope {
        // 1. Publish BEFORE await
        val earlyReply = TurnControlReply(ok = true, newEpoch = 4L, latestIndex = 15)
        store.publishCommandReply("cmd-early", earlyReply)
        val receivedEarly = store.awaitCommandReply("cmd-early", timeoutMs = 2_000L)
        assertEq(earlyReply, receivedEarly, "reply published before await")

        // 2. Publish AFTER await starts
        val lateReply = TurnControlReply(ok = false, errorCode = "STALE", errorMessage = "epoch changed")
        val waiter = async {
            store.awaitCommandReply("cmd-late", timeoutMs = 5_000L)
        }
        // Small yield / delay so waiter subscribes before publish
        kotlinx.coroutines.delay(50L)
        store.publishCommandReply("cmd-late", lateReply)
        assertEq(lateReply, withTimeout(5.seconds) { waiter.await() }, "reply published after await")

        // 3. Timeout when no reply published
        val timedOut = store.awaitCommandReply("cmd-missing", timeoutMs = 80L)
        assertEq(null, timedOut, "missing reply should time out to null")
    }

    public actual suspend fun testListActiveAgentIdsAndMultiAgentIsolation(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    ) {
        val a1 = AgentId(201)
        val a2 = AgentId(202)
        val a3 = AgentId(203)

        assertEq(emptySet<AgentId>(), store.listActiveAgentIds())

        store.startTurn(a1, "t1", TurnState.RequestLlm.Streaming(epoch = 1L, latestIndex = 0))
        store.startTurn(a2, "t2", TurnState.ExecuteTool.Dispatched(epoch = 1L, latestIndex = 0))
        assertEq(setOf(a1, a2), store.listActiveAgentIds())

        // Controls on a1 do not affect a2
        store.enqueueControl(a1, TurnControl.Resume("r1"))
        assertEq(true, store.hasPendingControls(a1))
        assertEq(false, store.hasPendingControls(a2))

        // Finishing a2 removes only a2
        store.finishTurn(a2, "t2", force = false)
        assertEq(setOf(a1), store.listActiveAgentIds())

        // Starting a3 and expiring a1 + a3: evicted agents disappear from listActiveAgentIds
        // even before removeWatchdogIfClaimed is called
        store.startTurn(a3, "t3", TurnState.Compacting.Running(epoch = 1L, latestIndex = 0))
        assertEq(setOf(a1, a3), store.listActiveAgentIds())

        advanceMs(6_000L)
        val claimed = store.claimExpiredWatchdog(limit = 64)
        assertEq(setOf(a1, a3), claimed.map { it.agentId }.toSet())
        assertEq(emptySet<AgentId>(), store.listActiveAgentIds(), "evicted turns must not appear active")

        for (entry in claimed) {
            assertEq(true, store.removeWatchdogIfClaimed(entry))
        }
        store.clearControls(a1)
    }
}
